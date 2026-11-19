package io.github.paopaonb666.agentbase.toolkit.parsing;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * PDF 解析器（PDFBox，对应 Python 侧 pypdf 的 {@code parsing/pdf.py}）。
 *
 * <p>逐页提取文本后按页拼接（沿用 chat-agent 已验证的做法）；{@code pages}
 * 参数支持 {@code "1-3,5"} 这类页码选择，让模型可以分批读取大文档而不是
 * 一次性吞下全文。
 *
 * <p>扫描版 PDF（纯图片页）的提取结果是空文本——这不是错误：返回空文本
 * 并保留页数元信息，由上层工具决定如何向模型解释（例如提示"可能是
 * 扫描件"）。加密 PDF（带密码）抛出专门的文案（对应 Python 的
 * {@code is_encrypted} 检查；PDFBox 对带用户密码的文件在 load 期抛
 * {@link InvalidPasswordException}，同样归入该文案）。
 *
 * <p><b>资源防护（审查 F-16 实测加固）</b>：PDFBox 对内容流没有 POI 式的
 * 膨胀比/条目大小防护——实测 5MB 输入（99MB FlateDecode 文本流）打满
 * 10s HTTP 线程（提取全量后才被 maxOutputChars 截断）、9.6MB 输入（38k
 * 空文本页）让页循环跑 5 分钟不结束。两层防线：① 字符预算——Stripper
 * 写出累计超 {@code charBudget} 即中止（内部提取不再全量跑完）；② 页循环
 * deadline——超 {@code deadlineMillis} 即带 truncated 标志收口（空文本页
 * 不产生字符输出，绕过①的页数放大被②兜住）。触发任意一层都返回部分文本
 * + {@code truncated=true}，不报错（诚实告知"没读完"优于丢弃整份文档）。
 */
public final class PdfParser {

    private PdfParser() {
    }

    /** 预算触发的内部中止信号（逐页循环捕获，转为 truncated 收口）。 */
    private static final class BudgetExceeded extends RuntimeException {
    }

    /**
     * 内容流解压上限（审查 F-16 实测加固）：单流 32MB / 全文档累计 64MB。
     * PDFBox 声明的 {@code /Length} 只是压缩字节——5MB 上传解压出 99MB
     * 文本流实测打满 10s CPU；Stripper 的 sortByPosition 在页尾才写输出，
     * 字符预算挡不住解析阶段的 TextPosition 累积，必须在解码层预扫拒绝。
     */
    private static final long MAX_CONTENT_STREAM_BYTES = 32L * 1024 * 1024;
    private static final long MAX_CUMULATIVE_CONTENT_BYTES = 64L * 1024 * 1024;

    /** 带写出预算的 Stripper：累计写出字符超预算即中止提取。 */
    private static final class BudgetedStripper extends PDFTextStripper {
        private long remainingChars;

        BudgetedStripper(long charBudget) throws IOException {
            this.remainingChars = charBudget;
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions)
                throws IOException {
            if (remainingChars <= 0) {
                throw new BudgetExceeded();
            }
            remainingChars -= text.codePointCount(0, text.length());
            super.writeString(text, textPositions);
        }
    }

    /**
     * 解析 PDF 字节流；{@code pages} 为可选页码选择（如 {@code "1-3,5"}，1-based）。
     * 旧签名兼容形态：无预算/无时限（既有测试语料与调用方语义不变）。
     */
    public static ParseResult parse(byte[] data, String pages) {
        return parse(data, pages, Integer.MAX_VALUE, Long.MAX_VALUE);
    }

    /** 全量形态：字符预算 + 页循环 deadline（parseDocument 生产入口专用）。 */
    public static ParseResult parse(byte[] data, String pages, long charBudget,
                                    long deadlineMillis) {
        List<String> texts = new ArrayList<>();
        int total;
        boolean stoppedEarly = false;
        long deadline = deadlineMillis == Long.MAX_VALUE
                ? Long.MAX_VALUE : System.nanoTime() + deadlineMillis * 1_000_000L;
        try (PDDocument document = PDDocument.load(data)) {
            if (document.isEncrypted()) {
                throw new DocumentParseError("PDF 已加密，无法解析：请先提供解密后的文件");
            }
            total = document.getNumberOfPages();
            prescanContentStreams(document, total, deadline);
            List<Integer> pageNumbers = new ArrayList<>();
            if (pages != null) {
                pageNumbers.addAll(PageSelection.parse(pages, total));
            } else {
                for (int p = 1; p <= total; p++) {
                    pageNumbers.add(p);
                }
            }
            BudgetedStripper stripper = new BudgetedStripper(charBudget);
            stripper.setSortByPosition(true);
            for (int pageNumber : pageNumbers) {
                // 页循环 deadline（F-16 V4c 实测：38k 空文本页 5 分钟不收尾——
                // 空页不触发字符预算，必须独立时限兜住）。
                if (System.nanoTime() >= deadline) {
                    stoppedEarly = true;
                    break;
                }
                stripper.setStartPage(pageNumber);
                stripper.setEndPage(pageNumber);
                try {
                    texts.add(stripper.getText(document));
                } catch (BudgetExceeded abort) {
                    // 字符预算触顶：中止提取（本页部分产出随异常丢弃），诚实标注截断。
                    stoppedEarly = true;
                    break;
                }
            }
        } catch (DocumentParseError e) {
            throw e;
        } catch (InvalidPasswordException e) {
            throw new DocumentParseError("PDF 已加密，无法解析：请先提供解密后的文件");
        } catch (IOException | RuntimeException e) {
            throw new DocumentParseError(
                    "PDF 解析失败：文件可能已损坏或不是有效的 PDF（"
                            + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
        }
        return new ParseResult(String.join("\n", texts), "pdf", total, null, stoppedEarly);
    }

    /**
     * 内容流预扫（审查 F-16 V3c 加固 + 对抗复审 XObject 突破口封堵）：解码
     * 各页 content stream 并计字节，超限抛 DocumentParseError——把「解压
     * 放大」拒在文本提取之前。覆盖面：页 CONTENTS（单流或数组拼接）+
     * <b>页资源里的 Form XObject 流（/Do 经 processChildStream 进入提取，
     * 与页流同权计入上限；递归展开嵌套 Form，深度与环双守卫）</b>——对抗
     * 复审实测：只扫 CONTENTS 时 5.2MB 文件（16×8MB Form XObject）绕过
     * 全部上限直达 OOM。Type3 CharProcs 实测不进文本提取（LegacyStreamEngine
     * 无下钻），不计入。预扫与提取共享同一 deadline（38k 页预扫本身 ~76s
     * ——逐页解码也是 CPU 放大面）；预扫到点提前收口，后续页交给提取循环
     * 的 deadline 判定（truncated 语义一致）。解码错误归一为可读文案。
     */
    private static void prescanContentStreams(PDDocument document, int total, long deadline) {
        long[] cumulative = {0};
        for (int p = 1; p <= total; p++) {
            if (System.nanoTime() >= deadline) {
                return;
            }
            org.apache.pdfbox.pdmodel.PDPage page = document.getPage(p - 1);
            org.apache.pdfbox.cos.COSDictionary pageDict = page.getCOSObject();
            org.apache.pdfbox.cos.COSBase contents =
                    pageDict.getDictionaryObject(org.apache.pdfbox.cos.COSName.CONTENTS);
            if (contents instanceof org.apache.pdfbox.cos.COSStream stream) {
                countStream(stream, cumulative);
            } else if (contents instanceof org.apache.pdfbox.cos.COSArray array) {
                for (int i = 0; i < array.size(); i++) {
                    if (array.get(i) instanceof org.apache.pdfbox.cos.COSStream stream) {
                        countStream(stream, cumulative);
                    }
                }
            }
            // Form XObject 递归（继承资源由 PDResources 解析；深度/环守卫防
            // 自指构造——PDFBox 自身递归上限 50，这里取更紧的 24）。
            org.apache.pdfbox.pdmodel.PDResources resources = page.getResources();
            if (resources != null) {
                prescanXObjects(resources, cumulative, deadline, 0,
                        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
            }
        }
    }

    /** Form XObject 递归预扫：解码每个 Form 的内容流并下钻其资源。 */
    private static void prescanXObjects(org.apache.pdfbox.pdmodel.PDResources resources,
                                        long[] cumulative, long deadline, int depth,
                                        java.util.Set<org.apache.pdfbox.cos.COSStream> visited) {
        if (depth > 24 || System.nanoTime() >= deadline) {
            return;
        }
        for (org.apache.pdfbox.cos.COSName name : resources.getXObjectNames()) {
            if (System.nanoTime() >= deadline) {
                return;
            }
            org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject form;
            try {
                form = resources.getXObject(name) instanceof org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject f
                        ? f : null;
            } catch (IOException e) {
                // 损坏的 XObject 条目：与 Stripper 阶段同口径归一。
                throw new DocumentParseError(
                        "PDF 解析失败：文件可能已损坏或不是有效的 PDF（"
                                + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
            }
            if (form == null) {
                continue; // Image 等不进文本提取的形态（解码由渲染路径承担）
            }
            org.apache.pdfbox.cos.COSStream formStream = form.getCOSObject();
            if (!visited.add(formStream)) {
                continue; // 环守卫
            }
            countStream(formStream, cumulative);
            org.apache.pdfbox.pdmodel.PDResources formResources = form.getResources();
            if (formResources != null) {
                prescanXObjects(formResources, cumulative, deadline, depth + 1, visited);
            }
        }
    }

    /**
     * 解码单个流并计数；超限抛 DocumentParseError。
     *
     * <p><b>不能走 {@code createInputStream()}</b>（对抗复审实证）：PDFBox 2.0
     * 的过滤解码是<b>急切</b>的——FlateFilter 把整条流解压进 scratch 缓冲后才
     * 返回 InputStream，32MB 读数上限在 2GB 解压完成之前永远不触发（OOM 在
     * 解码内部发生）。这里手动有界解码：raw 流（压缩字节已被 10MB 输入帽
     * 限定）+ {@link InflaterInputStream} 真惰性读取，Flate 滤链之外的滤器
     * 退化为 raw 计数（LZW 等同量级膨胀滤器的漏网由 parseDocument 的 OOM
     * 收口兜底为干净错误）。
     */
    private static void countStream(org.apache.pdfbox.cos.COSStream stream, long[] cumulative) {
        try (java.io.InputStream in = boundedDecode(stream)) {
            long perStream = 0;
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                perStream += read;
                cumulative[0] += read;
                if (perStream > MAX_CONTENT_STREAM_BYTES
                        || cumulative[0] > MAX_CUMULATIVE_CONTENT_BYTES) {
                    throw new DocumentParseError(
                            "PDF 内容流解压后超出上限（单流 " + MAX_CONTENT_STREAM_BYTES
                                    + " 字节 / 累计 " + MAX_CUMULATIVE_CONTENT_BYTES
                                    + " 字节），已拒绝解析；请提供拆分后的文档");
                }
            }
        } catch (DocumentParseError e) {
            throw e;
        } catch (IOException e) {
            throw new DocumentParseError(
                    "PDF 解析失败：文件可能已损坏或不是有效的 PDF（"
                            + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
        }
    }

    /**
     * 有界解码视图：Flate（单滤或全 Flate 滤链）经 raw 流惰性 inflater；
     * 其他滤器原样返回 raw（计数压缩字节——对 hex/ascii85 的 2:1/1.25:1
     * 膨胀偏保守，对 LZW 的漏网由 OOM 收口兜底）。
     */
    private static java.io.InputStream boundedDecode(org.apache.pdfbox.cos.COSStream stream)
            throws IOException {
        java.io.InputStream raw = stream.createRawInputStream();
        org.apache.pdfbox.cos.COSBase filter =
                stream.getDictionaryObject(org.apache.pdfbox.cos.COSName.FILTER);
        boolean allFlate;
        if (filter == org.apache.pdfbox.cos.COSName.FLATE_DECODE) {
            allFlate = true;
        } else if (filter instanceof org.apache.pdfbox.cos.COSArray array && array.size() > 0) {
            allFlate = true;
            for (int i = 0; i < array.size(); i++) {
                allFlate &= array.get(i) == org.apache.pdfbox.cos.COSName.FLATE_DECODE;
            }
        } else {
            allFlate = false;
        }
        if (!allFlate) {
            return raw;
        }
        return new java.util.zip.InflaterInputStream(raw);
    }
}
