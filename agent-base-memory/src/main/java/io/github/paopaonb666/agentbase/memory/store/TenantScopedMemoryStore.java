package io.github.paopaonb666.agentbase.memory.store;

import io.github.paopaonb666.agentbase.core.security.TenantContext;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 记忆租户隔离装饰器：非 default 租户的 userId 在存储层以 tenant:userId 命名空间隔离。 */
public final class TenantScopedMemoryStore implements MemoryStore {

    private final MemoryStore delegate;

    public TenantScopedMemoryStore(MemoryStore delegate) {
        this.delegate = delegate;
    }

    private static String tenant() {
        String t = TenantContext.currentTenantId();
        return t == null || t.isBlank() || "default".equals(t) ? null : t;
    }

    private static String scope(String userId) {
        String t = tenant();
        if (t == null || userId == null || userId.isEmpty()) {
            return userId;
        }
        String prefix = t + ":";
        return userId.startsWith(prefix) ? userId : prefix + userId;
    }

    private static Models.MemoryRecord scopeRecord(Models.MemoryRecord r) {
        String uid = scope(r.userId());
        if (uid == null || uid.equals(r.userId())) return r;
        return new Models.MemoryRecord(r.memoryId(), uid, r.agentId(), r.kind(), r.content(),
                r.tags(), r.embedding(), r.embeddingDim(), r.salience(), r.status(),
                r.sourceThreadId(), r.sourceRefs(), r.createdAt(), r.updatedAt(),
                r.lastAccessedAt(), r.accessCount());
    }

    private static Models.MemoryBlock scopeBlock(Models.MemoryBlock b) {
        String uid = scope(b.userId());
        if (uid == null || uid.equals(b.userId())) return b;
        return new Models.MemoryBlock(uid, b.agentId(), b.label(), b.content(),
                b.charLimit(), b.version(), b.updatedAt());
    }

    private static Models.SessionSummary scopeSummary(Models.SessionSummary s) {
        String uid = scope(s.userId());
        if (uid == null || uid.equals(s.userId())) return s;
        return new Models.SessionSummary(uid, s.threadId(), s.summary(), s.agentId(),
                s.coveredMessageCount(), s.updatedAt());
    }

    private static Models.DocChunk scopeChunk(Models.DocChunk c) {
        String uid = scope(c.userId());
        if (uid == null || uid.equals(c.userId())) return c;
        return new Models.DocChunk(c.chunkId(), c.fileId(), c.threadId(), uid, c.agentId(),
                c.ordinal(), c.text(), c.offsets(), c.embedding(), c.embeddingDim(), c.createdAt());
    }

    private static Models.MemoryOp scopeOp(Models.MemoryOp o) {
        String uid = scope(o.userId());
        if (uid == null || uid.equals(o.userId())) return o;
        return new Models.MemoryOp(o.opId(), o.op(), uid, o.agentId(), o.threadId(),
                o.detail(), o.status(), o.errorText(), o.durationMs(), o.createdAt());
    }

    private static Models.MemoryVersion scopeVersion(Models.MemoryVersion v) {
        String uid = scope(v.userId());
        if (uid == null || uid.equals(v.userId())) return v;
        return new Models.MemoryVersion(v.versionId(), v.memoryId(), uid, v.op(), v.content(),
                v.previousContent(), v.status(), v.createdAt());
    }

    @Override public void upsertMemory(Models.MemoryRecord record) { delegate.upsertMemory(scopeRecord(record)); }
    @Override public void upsertMemories(List<Models.MemoryRecord> records) {
        delegate.upsertMemories(records == null ? null : records.stream().map(TenantScopedMemoryStore::scopeRecord).toList());
    }
    @Override public Models.MemoryRecord getMemory(String memoryId) { return delegate.getMemory(memoryId); }
    @Override public boolean deleteMemory(String memoryId) { return delegate.deleteMemory(memoryId); }
    @Override public List<Models.MemoryRecord> listMemories(String userId, String agentId, boolean includeGlobal,
                                                            List<String> kinds, List<String> statuses, int limit, boolean excludeProfile) {
        return delegate.listMemories(scope(userId), agentId, includeGlobal, kinds, statuses, limit, excludeProfile);
    }
    @Override public List<Models.MemoryRecord> listMemories(String userId, String agentId, boolean includeGlobal,
                                                            List<String> kinds, List<String> statuses, int limit, boolean excludeProfile,
                                                            Double episodicCutoffBefore) {
        return delegate.listMemories(scope(userId), agentId, includeGlobal, kinds, statuses, limit, excludeProfile, episodicCutoffBefore);
    }
    @Override public void touchMemories(List<String> memoryIds) { delegate.touchMemories(memoryIds); }
    @Override public List<String> searchMemoryIds(String userId, String agentId, String query, int limit) {
        return delegate.searchMemoryIds(scope(userId), agentId, query, limit);
    }
    @Override public List<Models.MemoryRecord> listMemoriesNeedingEmbedding(int dims, int limit) {
        return delegate.listMemoriesNeedingEmbedding(dims, limit);
    }
    @Override public void upsertBlock(Models.MemoryBlock block) { delegate.upsertBlock(scopeBlock(block)); }
    @Override public Models.MemoryBlock getBlock(String userId, String agentId, String label) {
        return delegate.getBlock(scope(userId), agentId, label);
    }
    @Override public List<Models.MemoryBlock> listBlocks(String userId, String agentId) {
        return delegate.listBlocks(scope(userId), agentId);
    }
    @Override public List<Models.MemoryBlock> listBlocksFor(String userId, String agentId) {
        return delegate.listBlocksFor(scope(userId), agentId);
    }
    @Override public boolean deleteBlock(String userId, String agentId, String label) {
        return delegate.deleteBlock(scope(userId), agentId, label);
    }
    @Override public List<Models.MemoryBlock> listAllBlocks(String userId) {
        return delegate.listAllBlocks(scope(userId));
    }
    @Override public int deleteAllForUser(String userId) { return delegate.deleteAllForUser(scope(userId)); }
    @Override public Models.SessionSummary getSummary(String userId, String threadId) {
        return delegate.getSummary(scope(userId), threadId);
    }
    @Override public void upsertSummary(Models.SessionSummary summary) { delegate.upsertSummary(scopeSummary(summary)); }
    @Override public void putChunks(List<Models.DocChunk> chunks) {
        delegate.putChunks(chunks == null ? null : chunks.stream().map(TenantScopedMemoryStore::scopeChunk).toList());
    }
    @Override public List<Models.DocChunk> listChunks(String userId, String agentId, String fileId, int limit) {
        return delegate.listChunks(scope(userId), agentId, fileId, limit);
    }
    @Override public int countChunksForFile(String fileId) { return delegate.countChunksForFile(fileId); }
    @Override public Map<String, Integer> chunkCountsByFile(String userId) {
        return delegate.chunkCountsByFile(scope(userId));
    }
    @Override public int deleteChunksForFile(String fileId) { return delegate.deleteChunksForFile(fileId); }
    @Override public List<Models.DocChunk> listChunksNeedingEmbedding(int dims, int limit) {
        return delegate.listChunksNeedingEmbedding(dims, limit);
    }
    @Override public void recordOp(Models.MemoryOp op) { delegate.recordOp(scopeOp(op)); }
    @Override public void recordOps(List<Models.MemoryOp> ops) {
        delegate.recordOps(ops == null ? null : ops.stream().map(TenantScopedMemoryStore::scopeOp).toList());
    }
    @Override public List<Models.MemoryOp> listOps(String userId, int limit) {
        return delegate.listOps(userId == null ? null : scope(userId), limit);
    }
    @Override public List<Models.MemoryOp> listOps(String userId, String threadId, Double sinceEpochSeconds,
                                                  OpsCursor before, int limit) {
        return delegate.listOps(userId == null ? null : scope(userId), threadId, sinceEpochSeconds, before, limit);
    }
    @Override public List<Models.MemoryOp> listOps(String userId, String threadId, Double sinceEpochSeconds,
                                                  Double untilEpochSeconds, int offset, int limit) {
        return delegate.listOps(userId == null ? null : scope(userId), threadId, sinceEpochSeconds,
                untilEpochSeconds, offset, limit);
    }
    @Override public int deleteOldOps(double cutoffEpochSeconds) { return delegate.deleteOldOps(cutoffEpochSeconds); }
    @Override public void recordVersion(Models.MemoryVersion version) { delegate.recordVersion(scopeVersion(version)); }
    @Override public List<Models.MemoryVersion> listVersions(String memoryId, int limit) {
        return delegate.listVersions(memoryId, limit);
    }
    @Override public Models.MemoryVersion getVersion(String versionId) { return delegate.getVersion(versionId); }
    @Override public int deleteOldVersions(double cutoffEpochSeconds) { return delegate.deleteOldVersions(cutoffEpochSeconds); }
    @Override public void deleteForThread(String threadId) { delegate.deleteForThread(threadId); }
    @Override public int deleteMemoriesForThread(String threadId) { return delegate.deleteMemoriesForThread(threadId); }
    @Override public void saveJob(Models.MemoryJob job) { delegate.saveJob(job); }
    @Override public Optional<Models.MemoryJob> findJob(String jobId) { return delegate.findJob(jobId); }
    @Override public Optional<Models.MemoryJob> findJobByKey(String tenantId, String userId, String threadId,
                                                             String turnKey, String op) {
        return delegate.findJobByKey(tenantId, scope(userId), threadId, turnKey, op);
    }
    @Override public List<Models.MemoryJob> listPendingJobs(int limit) { return delegate.listPendingJobs(limit); }
    @Override public void updateJob(Models.MemoryJob job) { delegate.updateJob(job); }
    @Override public void close() { delegate.close(); }
}
