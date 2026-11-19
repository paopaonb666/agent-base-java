package io.github.paopaonb666.agentbase.toolkit.parsing;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文档解析层：多格式 → 统一的 {@link ParseResult}（对应 Python 侧
 * {@code parsing/__init__.py}）。支持 PDF（PDFBox）、DOCX（POI XWPF）、
 * TXT / Markdown（直接解码）。纯函数式：bytes 进、record 出，不做 IO、
 * 不碰网络与 LLM，便于单测与上层复用。
 *
 * <p>本层刻意不做工具封装：{@code read_document} 等工具属于 M4 的工具
 * 批次，在这层之上包装路径安全，超时则由共享池统一添加。限额（输入
 * 大小、输出长度）在本层强制执行，工具层无需重复关心。
 */
public final class DocumentParsers {

    /**
     * POI OOXML 单条目解压上限（审查 F-16 收紧，全局静态）：POI 默认
     * {@code maxEntrySize=4GB} 与「100MB 单 XML 记录」防护之间存在窗口——
     * 实测 1.2MB 输入（97MB 膨胀、膨胀比 0.0124 过 ratio 线）把 512m 堆的
     * 解析进程 OOM（DOM 实际内存 ≈ 膨胀字节 × 5-6，远早于记录帽触发）。
     * 32MB 上限把合法文档（单 XML 条目 >32MB 属病态）之外的全部膨胀拒在
     * DOM 解析之前；超限异常由 DocxParser 归一为 DocumentParseError。
     */
    private static final long POI_MAX_ENTRY_SIZE_BYTES = 32L * 1024 * 1024;

    static {
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(POI_MAX_ENTRY_SIZE_BYTES);
    }

    /** 输入大小封顶默认值（字节）：解析在内存中进行，上限挡住超大文件
     * 把工具线程拖入 OOM 的路径。与 Settings.DocParseSettings 默认值一致。 */
    public static final int DEFAULT_MAX_INPUT_BYTES = 10 * 1024 * 1024;

    /** 输出文本封顶默认值（字符）：防止整本 PDF 的文本一次性灌进模型上下文。 */
    public static final int DEFAULT_MAX_OUTPUT_CHARS = 50_000;

    /**
     * PDF 提取总时限（审查 F-16 实测加固，内容流预扫 + 逐页提取共享）：
     * 空文本页不触发字符预算，38k 页实测 5 分钟不收尾——10s 时限兜住页数
     * 放大与预扫逐页解码成本，超限返回部分文本 + truncated 标志（诚实告知
     * "没读完"）。合法大文档（数百页）实测提取在数秒内完成，余量充足。
     */
    static final long PDF_EXTRACTION_DEADLINE_MS = 10_000L;

    /** 扩展名 → 归一化格式名；大小写在查询前归一（对应 _SUFFIX_FORMATS）。 */
    private static final Map<String, String> SUFFIX_FORMATS = Map.of(
            "pdf", "pdf",
            "docx", "docx",
            "txt", "txt",
            "md", "markdown",
            "markdown", "markdown");

    private DocumentParsers() {
    }

    /** 当前环境可用的格式清单；Java 侧 POI 是硬依赖，docx 恒在。 */
    public static List<String> availableFormats() {
        List<String> formats = new ArrayList<>(List.of("docx", "markdown", "pdf", "txt"));
        formats.sort(String::compareTo);
        return formats;
    }

    /** 错误信息里展示的格式清单（Python list repr 形态：['docx', ...]）。 */
    private static String formatsRepr() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < availableFormats().size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("'").append(availableFormats().get(i)).append("'");
        }
        return sb.append("]").toString();
    }

    /**
     * 把文档字节流解析为统一的 {@link ParseResult}。
     *
     * @param filename        用于按扩展名推断格式（{@code report.pdf} / {@code notes.md}）
     * @param format          显式格式名，优先于扩展名推断
     * @param pages           页码选择（如 {@code "1-3,5"}）；仅 PDF 支持，其他格式忽略
     * @param maxInputBytes   输入超限直接报错
     * @param maxOutputChars  输出超限截断并置 {@code truncated} 标志
     */
    public static ParseResult parseDocument(byte[] data, String filename, String format,
                                            String pages, int maxInputBytes, int maxOutputChars) {
        if (maxInputBytes <= 0 || maxOutputChars <= 0) {
            throw new DocumentParseError(
                    "解析限额必须为正数：max_input_bytes=" + maxInputBytes
                            + ", max_output_chars=" + maxOutputChars);
        }
        if (data.length > maxInputBytes) {
            throw new DocumentParseError(
                    "文档超出大小上限：" + data.length + " 字节 > 上限 " + maxInputBytes
                            + " 字节；请拆分或压缩后重试");
        }

        String fmt = format != null ? format : inferFormat(filename);
        ParseResult parsed;
        try {
            switch (fmt) {
                case "pdf" -> parsed = PdfParser.parse(data, pages, maxOutputChars,
                        PDF_EXTRACTION_DEADLINE_MS);
                case "docx" -> parsed = DocxParser.parse(data);
                case "txt", "markdown" -> parsed = TextParser.parse(data, fmt);
                default -> throw new DocumentParseError(
                        "不支持的文档格式 '" + fmt + "'；当前可用：" + formatsRepr());
            }
        } catch (OutOfMemoryError oom) {
            // 审查 F-16 对抗复审收口：恶意文档在深层解析（POI DOM/PDFBox 对象图）
            // 里的 OOM 此前穿透 DocumentParseError 层直达容器（GlobalExceptionHandler
            // 只接 Exception）——请求作用域的解析收口为干净的解析错误，把
            // "上传一份文件撕开 JVM 堆"变成可拒绝的 4xx。
            throw new DocumentParseError(
                    "文档解析资源超限（内容膨胀后超出内存预算）：请拆分或压缩后重试");
        }

        if (parsed.text().length() > maxOutputChars) {
            parsed = parsed.withText(parsed.text().substring(0, maxOutputChars));
        }
        return parsed;
    }

    /** 按扩展名推断格式；无法推断时给出"怎么才能推断"的可读错误。 */
    static String inferFormat(String filename) {
        if (filename == null || filename.isEmpty()) {
            throw new DocumentParseError(
                    "无法确定文档格式：请提供带扩展名的 filename，或显式指定 format");
        }
        // PurePath().suffix：最后一个点之后的部分（文件名以点开头时无后缀）。
        String name = filename;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        String suffix = dot > 0 ? name.substring(dot + 1).toLowerCase() : "";
        String fmt = SUFFIX_FORMATS.get(suffix);
        if (fmt == null) {
            throw new DocumentParseError(
                    "无法识别的文档扩展名 '" + suffix + "'（filename='" + filename
                            + "'）；当前可用：" + formatsRepr());
        }
        return fmt;
    }
}
