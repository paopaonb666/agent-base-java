package io.github.paopaonb666.agentbase.extensions.filestore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.config.Settings;

/**
 * 上传附件存储的两后端实现 + 装配工厂（对应 Python 侧
 * {@code extensions/filestore.py} 的 Store 与
 * {@code build_uploaded_file_store}）。
 *
 * <p>设计要点（继承自 Python 侧模块 docstring）：
 * <ul>
 *   <li><b>原始字节入库</b>（LONGBLOB）：与提取文本并存——未来可以
 *       换更好的解析器重新解析、可以扩展下载端点；统一收进存储后端，
 *       零磁盘管理。</li>
 *   <li><b>存储后端跟随 checkpointer</b>（memory/mysql；ADR-016 起 sqlite
 *       已移除），与 toollog 同款装配语义；建表 DDL 与 alembic 0003 + 0006
 *       的合并形态一致（含 {@code user_id} 属主列），未跑迁移的库也能自举。</li>
 *   <li><b>孤儿清理</b>：thread_id 为空且 created_at 超过
 *       {@link UploadedFileStore#ORPHAN_MAX_AGE_HOURS}（24h）的行由
 *       {@code purgeOrphans} 机会式删除。</li>
 * </ul>
 *
 * <p>memory → 进程内字典；mysql → 共享 HikariCP 池（对应 aiomysql 按操作
 * 连接）。后端未知时工厂返回 null（附件功能停用）。
 */
public final class UploadedFileStores {

    private static final Logger LOG = LoggerFactory.getLogger(UploadedFileStores.class);

    /** MySQL 建表 DDL：alembic 0003 + 0006 的合并形态（user_id 列位于
     * module 之后，与 0006 的 {@code AFTER `module`} 一致）。幂等可重复
     * 执行，未跑迁移的库首写时自举。 */
    private static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS uploaded_files (
              file_id VARCHAR(32) PRIMARY KEY,
              thread_id VARCHAR(190) NOT NULL DEFAULT '',
              module VARCHAR(64) NOT NULL DEFAULT '',
              user_id VARCHAR(64) NOT NULL DEFAULT '',
              filename VARCHAR(255) NOT NULL,
              format VARCHAR(16) NOT NULL,
              pages INT NULL,
              paragraphs INT NULL,
              truncated SMALLINT NOT NULL DEFAULT 0,
              text_len INT NOT NULL DEFAULT 0,
              warning VARCHAR(500) NOT NULL DEFAULT '',
              extracted_text LONGTEXT,
              content LONGBLOB,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              INDEX idx_uf_thread (thread_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    /** SELECT 列清单（MySQL 形态，14 列，含 created_at——对齐 Python 侧）。 */
    private static final String MYSQL_SELECT_COLUMNS =
            "file_id, thread_id, module, user_id, filename, format, pages, paragraphs,"
                    + " truncated, text_len, warning, extracted_text, content, created_at";

    /** 列裁剪（WP2 条目 16）：META 不取正文/原始字节。 */
    private static final String MYSQL_SELECT_META =
            "file_id, thread_id, module, user_id, filename, format, pages, paragraphs,"
                    + " truncated, text_len, warning, created_at";

    /** 列裁剪：TEXT 取 extracted_text，不取 content。 */
    private static final String MYSQL_SELECT_TEXT =
            "file_id, thread_id, module, user_id, filename, format, pages, paragraphs,"
                    + " truncated, text_len, warning, extracted_text, created_at";

    private static String selectColumns(UploadedFileStore.Mode mode) {
        return switch (mode) {
            case META -> MYSQL_SELECT_META;
            case TEXT -> MYSQL_SELECT_TEXT;
            case FULL -> MYSQL_SELECT_COLUMNS;
        };
    }

    private static final String MYSQL_INSERT_SQL =
            "INSERT INTO uploaded_files (file_id, thread_id, module, user_id,"
                    + " filename, format, pages, paragraphs, truncated, text_len, warning,"
                    + " extracted_text, content)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private UploadedFileStores() {}

    /** 按 settings 装配附件存储（跟随 checkpointer 后端）；未知后端返回 null。 */
    public static UploadedFileStore build(Settings settings) {
        String backend = settings.checkpointer.backend;
        return switch (backend) {
            case "memory" -> new MemoryUploadedFileStore();
            case "mysql" -> new MySqlUploadedFileStore(settings);
            default -> {
                LOG.warn("filestore: unknown checkpointer backend '{}'; attachments disabled", backend);
                yield null;
            }
        };
    }

    // ── 行映射与参数填充（三后端共用） ──────────────────────────────

    /** 文本列统一空串归一（对应 Python {@code row[i] or ""}）。 */
    private static String textOrEmpty(String value) {
        return value == null ? "" : value;
    }

    /** 截断列 SMALLINT/INTEGER → boolean。 */
    private static int boolToInt(boolean value) {
        return value ? 1 : 0;
    }

    /** 当前时间（epoch 秒，浮点；对应 Python {@code time.time()}）。 */
    private static double nowSeconds() {
        return System.currentTimeMillis() / 1000.0;
    }

    /** 填充 save 的占位符（不含 created_at：由 MySQL 默认值填充）。 */
    private static int fillColumns(PreparedStatement ps, UploadedFileInfo info, int startIndex)
            throws SQLException {
        int i = startIndex;
        ps.setString(i++, info.fileId());
        ps.setString(i++, info.threadId());
        ps.setString(i++, info.module());
        ps.setString(i++, info.userId());
        ps.setString(i++, info.filename());
        ps.setString(i++, info.format());
        if (info.pages() == null) {
            ps.setNull(i++, java.sql.Types.INTEGER);
        } else {
            ps.setInt(i++, info.pages());
        }
        if (info.paragraphs() == null) {
            ps.setNull(i++, java.sql.Types.INTEGER);
        } else {
            ps.setInt(i++, info.paragraphs());
        }
        ps.setInt(i++, boolToInt(info.truncated()));
        ps.setInt(i++, info.textLen());
        ps.setString(i++, info.warning());
        ps.setString(i++, info.extractedText());
        ps.setBytes(i++, info.content());
        return i;
    }

    /**
     * 进程内字典；memory 后端（重启即丢）与测试用。方法级 synchronized
     * 保证并发安全（对应 Python 事件循环的串行化语义）。
     */
    public static final class MemoryUploadedFileStore implements UploadedFileStore {

        private final Map<String, UploadedFileInfo> files = new LinkedHashMap<>();

        @Override
        public synchronized void save(UploadedFileInfo info) {
            files.put(info.fileId(), info);
        }

        @Override
        public synchronized List<UploadedFileInfo> getMany(List<String> fileIds) {
            // 按 get_many 的请求顺序返回，注入顺序与前端附件列表一致。
            List<UploadedFileInfo> found = new ArrayList<>();
            for (String fid : fileIds) {
                UploadedFileInfo info = files.get(fid);
                if (info != null) {
                    found.add(info);
                }
            }
            return found;
        }

        @Override
        public synchronized void bindThread(List<String> fileIds, String threadId) {
            for (String fid : fileIds) {
                UploadedFileInfo info = files.get(fid);
                if (info == null) {
                    continue;
                }
                // S5：已被其他线程绑定的不覆写（防跨线程级联删除）。
                if (!info.threadId().isEmpty() && !info.threadId().equals(threadId)) {
                    continue;
                }
                // record 不可变：生成替换副本（对应 dataclasses.replace）。
                files.put(fid, info.withThreadId(threadId));
            }
        }

        @Override
        public synchronized List<UploadedFileInfo> listForUser(String userId, String module, int limit) {
            List<UploadedFileInfo> matched = new ArrayList<>();
            for (UploadedFileInfo info : files.values()) {
                if (info.userId().equals(userId) && (module == null || info.module().equals(module))) {
                    matched.add(info);
                }
            }
            // 创建时间倒序（稳定排序：并列时保持插入顺序，与 Python sort 一致）。
            matched.sort(Comparator.comparingDouble(UploadedFileInfo::createdAt).reversed());
            int capped = Math.min(matched.size(), Math.max(1, limit));
            return List.copyOf(matched.subList(0, capped));
        }

        @Override
        public synchronized List<UploadedFileInfo> listVisibleForUser(String userId) {
            // 查询级排除（L92）：哨兵行不占 limit 预算；排序/上限语义与
            // listForUser(userId, null, 200) 完全一致。
            List<UploadedFileInfo> visible = new ArrayList<>();
            for (UploadedFileInfo info : files.values()) {
                if (info.userId().equals(userId)
                        && !UploadedFileStore.TOOL_RESULT_MODULE.equals(info.module())) {
                    visible.add(info);
                }
            }
            visible.sort(Comparator.comparingDouble(UploadedFileInfo::createdAt).reversed());
            int capped = Math.min(visible.size(), 200);
            return List.copyOf(visible.subList(0, capped));
        }

        @Override
        public synchronized void deleteForThread(String threadId) {
            files.values().removeIf(info -> info.threadId().equals(threadId));
        }

        @Override
        public synchronized boolean deleteFile(String fileId) {
            return files.remove(fileId) != null;
        }

        @Override
        public synchronized int purgeOrphans(int maxAgeHours) {
            double cutoff = nowSeconds() - maxAgeHours * 3600.0;
            List<String> stale = new ArrayList<>();
            for (Map.Entry<String, UploadedFileInfo> e : files.entrySet()) {
                if (e.getValue().threadId().isEmpty() && e.getValue().createdAt() < cutoff) {
                    stale.add(e.getKey());
                }
            }
            for (String fid : stale) {
                files.remove(fid);
            }
            return stale.size();
        }
    }

    /**
     * MySQL 附件表：共享 HikariCP 池（A-5 前为 DriverManager 短连接——#161
     * 漏改点，审查只点了 toollog 本处同病；对应 aiomysql 按操作连接）。
     * 建表 DDL 首写时执行（幂等，alembic 0003 + 0006 的合并形态）。
     */
    public static final class MySqlUploadedFileStore implements UploadedFileStore, UploadedFileStore.ModeAware {

        private final Settings settings;
        private volatile boolean tableReady = false;

        public MySqlUploadedFileStore(Settings settings) {
            this.settings = settings;
        }

        private Connection connect() throws SQLException {
            var s = settings.checkpointer;
            // A-5：DriverManager 裸短连接迁入共享池；URL 规范串单源
            // MySqlPools.jdbcUrl（裸 URL 缺 query 参数——MySQL 8 默认认证下
            // 缺 allowPublicKeyRetrieval 可能直接建连失败）。
            return io.github.paopaonb666.agentbase.core.storage.MySqlPools.pool(
                    io.github.paopaonb666.agentbase.core.storage.MySqlPools.jdbcUrl(
                            s.mysqlHost, s.mysqlPort, s.mysqlDatabase),
                    s.mysqlUser, s.mysqlPassword.value()).getConnection();
        }

        @Override
        public void save(UploadedFileInfo info) {
            try (Connection conn = connect()) {
                if (!tableReady) {
                    try (Statement st = conn.createStatement()) {
                        st.execute(MYSQL_DDL);
                    }
                    tableReady = true;
                }
                try (PreparedStatement ps = conn.prepareStatement(MYSQL_INSERT_SQL)) {
                    fillColumns(ps, info, 1);
                    ps.executeUpdate();
                }
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql save failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<UploadedFileInfo> getMany(List<String> fileIds) {
            return getMany(fileIds, UploadedFileStore.Mode.FULL);
        }

        @Override
        public List<UploadedFileInfo> getMany(List<String> fileIds, UploadedFileStore.Mode mode) {
            if (fileIds.isEmpty()) {
                return List.of();
            }
            String placeholders = String.join(",", Collections.nCopies(fileIds.size(), "?"));
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT " + selectColumns(mode) + " FROM uploaded_files"
                                 + " WHERE file_id IN (" + placeholders + ")")) {
                for (int i = 0; i < fileIds.size(); i++) {
                    ps.setString(i + 1, fileIds.get(i));
                }
                return readInRequestOrder(ps, fileIds, mode);
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql get_many failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void bindThread(List<String> fileIds, String threadId) {
            if (fileIds.isEmpty()) {
                return;
            }
            String placeholders = String.join(",", Collections.nCopies(fileIds.size(), "?"));
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE uploaded_files SET thread_id = ? WHERE file_id IN ("
                                 + placeholders + ") AND (thread_id = '' OR thread_id = ?)")) {
                ps.setString(1, threadId);
                for (int i = 0; i < fileIds.size(); i++) {
                    ps.setString(i + 2, fileIds.get(i));
                }
                ps.setString(fileIds.size() + 2, threadId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql bind_thread failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void deleteForThread(String threadId) {
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(
                         "DELETE FROM uploaded_files WHERE thread_id = ?")) {
                ps.setString(1, threadId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql delete_for_thread failed: " + e.getMessage(), e);
            }
        }

        @Override
        public int purgeOrphans(int maxAgeHours) {
            // #268：判定从「单条 DELETE 的 WHERE 比较」改为
            // 「读侧解析后对象比较，命中逐 id 删」。created_at 走 rs.getTimestamp
            // （与 toInfo 的转换口径一致，逆操作即原 Timestamp.valueOf 写法），
            // 行级异常 WARN 跳过不误删。Python 侧仍是文本序比较，差异登记在案。
            LocalDateTime cutoff = LocalDateTime.now().minusHours(maxAgeHours);
            List<String> stale = new ArrayList<>();
            int deleted = 0;
            try (Connection conn = connect()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT file_id, created_at FROM uploaded_files WHERE thread_id = ''");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String fileId = rs.getString(1);
                        try {
                            Timestamp created = rs.getTimestamp(2);
                            if (created != null && created.toLocalDateTime().isBefore(cutoff)) {
                                stale.add(fileId);
                            }
                        } catch (SQLException rowFailure) {
                            LOG.warn("filestore: mysql purge_orphans 跳过畸形 created_at 行"
                                    + "（不判死不误删）: file_id={}", fileId, rowFailure);
                        }
                    }
                }
                for (String fileId : stale) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM uploaded_files WHERE file_id = ?")) {
                        ps.setString(1, fileId);
                        deleted += Math.max(0, ps.executeUpdate());
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql purge_orphans failed: " + e.getMessage(), e);
            }
            return deleted;
        }

        @Override
        public boolean deleteFile(String fileId) {
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(
                         "DELETE FROM uploaded_files WHERE file_id = ?")) {
                ps.setString(1, fileId);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql delete_file failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<UploadedFileInfo> listForUser(String userId, String module, int limit) {
            return listForUserInternal(userId, module, null, limit);
        }

        @Override
        public List<UploadedFileInfo> listVisibleForUser(String userId) {
            // 查询级下推（L92）：AND module != ? 让 LIMIT 预算花在真实文件上。
            return listForUserInternal(userId, null, UploadedFileStore.TOOL_RESULT_MODULE, 200);
        }

        /** listForUser 的查询体：module=等值过滤；excludeModule=排除哨兵行（L92）。 */
        private List<UploadedFileInfo> listForUserInternal(
                String userId, String module, String excludeModule, int limit) {
            StringBuilder sql = new StringBuilder("SELECT " + MYSQL_SELECT_META
                    + " FROM uploaded_files WHERE user_id = ?");
            if (module != null) {
                sql.append(" AND module = ?");
            }
            if (excludeModule != null) {
                sql.append(" AND module != ?");
            }
            sql.append(" ORDER BY created_at DESC LIMIT ?");
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                int i = 1;
                ps.setString(i++, userId);
                if (module != null) {
                    ps.setString(i++, module);
                }
                if (excludeModule != null) {
                    ps.setString(i++, excludeModule);
                }
                ps.setInt(i++, Math.max(1, limit));
                List<UploadedFileInfo> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(toInfo(rs, UploadedFileStore.Mode.META));
                    }
                }
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("filestore: mysql list_for_user failed: " + e.getMessage(), e);
            }
        }

        /** 按请求顺序整理命中行（get_many 的保序语义，与 Python 侧一致）。 */
        private static List<UploadedFileInfo> readInRequestOrder(PreparedStatement ps, List<String> fileIds,
                                                                 UploadedFileStore.Mode mode)
                throws SQLException {
            Map<String, UploadedFileInfo> infos = new LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UploadedFileInfo info = toInfo(rs, mode);
                    infos.put(info.fileId(), info);
                }
            }
            List<UploadedFileInfo> found = new ArrayList<>();
            for (String fid : fileIds) {
                UploadedFileInfo info = infos.get(fid);
                if (info != null) {
                    found.add(info);
                }
            }
            return found;
        }

        /** 行 → record（按模式列序映射；created_at 由 TIMESTAMP 反推 epoch 秒）。 */
        private static UploadedFileInfo toInfo(ResultSet rs, UploadedFileStore.Mode mode) throws SQLException {
            int createdIndex = switch (mode) {
                case META -> 12;
                case TEXT -> 13;
                case FULL -> 14;
            };
            Timestamp created = rs.getTimestamp(createdIndex);
            String extractedText = mode == UploadedFileStore.Mode.META
                    ? "" : textOrEmpty(rs.getString(12));
            byte[] content = mode == UploadedFileStore.Mode.FULL ? rs.getBytes(13) : null;
            return new UploadedFileInfo(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    textOrEmpty(rs.getString(4)),
                    rs.getString(5),
                    rs.getString(6),
                    (Integer) rs.getObject(7),
                    (Integer) rs.getObject(8),
                    rs.getInt(9) != 0,
                    rs.getInt(10),
                    textOrEmpty(rs.getString(11)),
                    extractedText,
                    content == null ? new byte[0] : content,
                    created != null ? created.getTime() / 1000.0 : nowSeconds());
        }
    }
}
