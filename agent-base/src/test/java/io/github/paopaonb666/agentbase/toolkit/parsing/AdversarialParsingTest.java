package io.github.paopaonb666.agentbase.toolkit.parsing;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对抗样本回归锁（审查 F-16 实测加固）：三类实测放大向量——DOCX 单条目
 * 解压超限（原样 1.2MB 输入 OOM 512m 堆）、PDF 巨型内容流（5MB 输入
 * 10s CPU）、PDF 海量空页（9.6MB 输入 5 分钟不收尾）。样本在测试内廉价
 * 构造（计数器熵压膨胀比、FlateDecode 手工 PDF），锁定「快速干净收尾」
 * 契约：要么 DocumentParseError，要么部分文本 + truncated=true。
 */
class AdversarialParsingTest {

    private static final int INPUT_CAP = 10 * 1024 * 1024;
    private static final int OUTPUT_CAP = 50_000;

    // ── 构造工具 ─────────────────────────────────────────────────────

    /** 计数器熵 DOCX：counter+重复行把膨胀比压在 POI ratio 防护线之上。 */
    private static byte[] docx(String documentXml) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write(("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    + "</Types>").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("_rels/.rels"));
            zip.write(("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                    + "</Relationships>").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(documentXml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static byte[] flate(byte[] data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream def = new DeflaterOutputStream(out)) {
            def.write(data);
        }
        return out.toByteArray();
    }

    /** 极简 PDF 构造（catalog/pages/font/N 页 + FlateDecode 内容流 + xref）。 */
    private static byte[] pdf(List<byte[]> pageContentStreams) throws Exception {
        List<byte[]> objs = new ArrayList<>();
        int nPages = pageContentStreams.size();
        int[] pageIds = new int[nPages];
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < nPages; i++) {
            pageIds[i] = 4 + 2 * i;
            kids.append(pageIds[i]).append(" 0 R ");
        }
        int fontId = 3;
        objs.add("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        objs.add(("2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + nPages + " >>\nendobj\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        objs.add(String.format(
                "%d 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n", fontId)
                .getBytes(StandardCharsets.ISO_8859_1));
        for (int i = 0; i < nPages; i++) {
            int pid = pageIds[i];
            int cid = pid + 1;
            byte[] z = flate(pageContentStreams.get(i));
            objs.add(String.format(
                    "%d 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                            + "/Resources << /Font << /F1 %d 0 R >> >> /Contents %d 0 R >>\nendobj\n",
                    pid, fontId, cid).getBytes(StandardCharsets.ISO_8859_1));
            ByteArrayOutputStream entry = new ByteArrayOutputStream();
            entry.write(String.format(
                    "%d 0 obj\n<< /Length %d /Filter /FlateDecode >>\nstream\n", cid, z.length)
                    .getBytes(StandardCharsets.ISO_8859_1));
            entry.write(z);
            entry.write("\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
            objs.add(entry.toByteArray());
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("%PDF-1.4\n".getBytes(StandardCharsets.ISO_8859_1));
        List<Integer> offsets = new ArrayList<>();
        int off = 9; // "%PDF-1.4\n".length()
        for (byte[] o : objs) {
            offsets.add(off);
            off += o.length;
            body.write(o);
        }
        int maxId = 3 + 2 * nPages;
        StringBuilder xref = new StringBuilder("xref\n0 ").append(maxId + 1)
                .append("\n0000000000 65535 f \n");
        for (int o : offsets) {
            xref.append(String.format("%010d 00000 n \n", o));
        }
        xref.append("trailer\n<< /Size ").append(maxId + 1)
                .append(" /Root 1 0 R >>\nstartxref\n").append(off).append("\n%%%%EOF\n");
        body.write(xref.toString().getBytes(StandardCharsets.ISO_8859_1));
        return body.toByteArray();
    }

    // ── 向量 1：DOCX 单条目解压超限（基线 1.2MB → OOM 512m 堆） ─────────

    @Test
    void docxEntryOverCapThrowsWithReadableMessage() throws Exception {
        StringBuilder xml = new StringBuilder(
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                        + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>");
        for (int i = 0; i < 200_000; i++) {
            xml.append("<w:p><w:r><w:t>").append(String.format("%09d ", i))
                    .append("A".repeat(200)).append("</w:t></w:r></w:p>");
        }
        xml.append("</w:body></w:document>");
        DocumentParseError error = assertThrows(DocumentParseError.class,
                () -> DocumentParsers.parseDocument(docx(xml.toString()), "bomb.docx",
                        null, null, INPUT_CAP, OUTPUT_CAP));
        assertTrue(error.getMessage().contains("DOCX 解析失败"), error.getMessage());
    }

    // ── 向量 2：PDF 巨型内容流（基线 5MB → 10.2s CPU） ──────────────────

    @Test
    void pdfHugeContentStreamRejectedByPrescan() throws Exception {
        // 40MB FlateDecode 文本流（> 32MB 单流上限、< 10MB 原始输入）→
        // 预扫快速拒绝（基线行为：99MB 流全量解析 10.2s）。
        StringBuilder stream = new StringBuilder();
        int y = 720;
        for (int i = 0; i < 800_000; i++) {
            stream.append("BT /F1 12 Tf 72 ").append(y)
                    .append(" Td (filler text here) Tj ET\n");
            y = y <= -1000 ? 720 : y - 1;
        }
        byte[] data = pdf(List.of(stream.toString().getBytes(StandardCharsets.ISO_8859_1)));
        DocumentParseError error = assertThrows(DocumentParseError.class,
                () -> DocumentParsers.parseDocument(data, "bomb.pdf", null, null,
                        INPUT_CAP, OUTPUT_CAP));
        assertTrue(error.getMessage().contains("内容流解压后超出上限"), error.getMessage());
    }

    // ── 向量 2'：流在预扫帽内但超字符预算 → 预算中止 + truncated ────────

    @Test
    void pdfStreamWithinPrescanCapStopsAtCharBudget() throws Exception {
        // 6MB 解压流（< 32MB 预扫帽）→ 预扫放行 → 提取在 50k 字符预算处
        // 中止：输出有界、truncated=true（基线行为：全量提取 ~10s）。
        // y 坐标全程递减（120k 个独立位置）——PDFBox 会折叠完全同位置的
        // 重复文本，构造必须让每行都是独立文本对象。
        StringBuilder stream = new StringBuilder();
        int y = 720;
        for (int i = 0; i < 120_000; i++) {
            stream.append("BT /F1 12 Tf 72 ").append(y)
                    .append(" Td (filler text here) Tj ET\n");
            y -= 1;
        }
        byte[] data = pdf(List.of(stream.toString().getBytes(StandardCharsets.ISO_8859_1)));
        ParseResult result = DocumentParsers.parseDocument(data, "budget.pdf", null, null,
                INPUT_CAP, OUTPUT_CAP);
        assertEquals("pdf", result.format());
        // 契约：预算中止 → 输出有界（可能 0 字——sortByPosition 下 PDFBox
        // 整页缓冲到页尾，页内触发的预算丢弃该页全部产出；多页文档则保留
        // 预算前已完成的页），truncated=true。
        assertTrue(result.text().length() <= OUTPUT_CAP, "输出有界：" + result.text().length());
        assertTrue(result.truncated(), "预算中止必须标注 truncated");
    }

    // ── 向量 3：PDF 海量空页（基线 9.6MB → 5 分钟不收尾） ────────────────

    @Test
    void pdfManyEmptyPagesStopAtDeadline() throws Exception {
        // 6k 空文本页（raw ~1.4MB）：空页不触发字符预算，deadline（测试注入
        // 1.5s）收口 → truncated=true（基线行为：38k 页 5 分钟+）。
        byte[] data = pdf(java.util.Collections.nCopies(6_000, new byte[0]));
        long deadlineMillis = 1_500L;
        ParseResult result = io.github.paopaonb666.agentbase.toolkit.parsing.PdfParser
                .parse(data, null, OUTPUT_CAP, deadlineMillis);
        assertEquals("pdf", result.format());
        assertTrue(result.truncated(), "deadline 收口必须标注 truncated");
        assertTrue(result.pages() != null && result.pages() >= 6_000, "总页数元信息保留");
    }

    // ── 合法样本零扰动 ──────────────────────────────────────────────────

    @Test
    void legitimateDocumentsStillParse() throws Exception {
        byte[] docxBytes = docx(
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                        + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                        + "<w:body><w:p><w:r><w:t>正常的一段话。</w:t></w:r></w:p></w:body></w:document>");
        ParseResult docxResult = DocumentParsers.parseDocument(docxBytes, "ok.docx",
                null, null, INPUT_CAP, OUTPUT_CAP);
        assertEquals("docx", docxResult.format());
        assertTrue(docxResult.text().contains("正常的一段话"));
        assertTrue(!docxResult.truncated());

        byte[] pdfBytes = pdf(List.of(
                "BT /F1 12 Tf 72 720 Td (Hello legitimate PDF) Tj ET\n".getBytes(StandardCharsets.ISO_8859_1)));
        ParseResult pdfResult = DocumentParsers.parseDocument(pdfBytes, "ok.pdf",
                null, null, INPUT_CAP, OUTPUT_CAP);
        assertEquals("pdf", pdfResult.format());
        assertTrue(pdfResult.text().contains("Hello legitimate PDF"),
                "合法 PDF 提取不受预扫/预算影响：" + pdfResult.text());
        assertTrue(!pdfResult.truncated());
    }
}
