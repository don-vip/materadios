package eu.materadios.service;

import java.awt.Color;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.openpdf.text.Chunk;
import org.openpdf.text.Document;
import org.openpdf.text.DocumentException;
import org.openpdf.text.Font;
import org.openpdf.text.Image;
import org.openpdf.text.Paragraph;
import org.openpdf.text.pdf.PdfWriter;
import org.openpdf.text.pdf.draw.LineSeparator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import eu.materadios.api.Message;
import eu.materadios.api.Topic;

/**
 * Generates a PDF for a Matera public topic (publication), embedding images and
 * referencing non-image attachments as separate files.
 */
@Service
public class TopicPdfService {

    private static final Logger log = LoggerFactory.getLogger(TopicPdfService.class);

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(Locale.FRENCH);

    private static final Font FONT_TITLE  = new Font(Font.HELVETICA, 16, Font.BOLD, Color.BLACK);
    private static final Font FONT_META   = new Font(Font.HELVETICA, 10, Font.ITALIC, Color.GRAY);
    private static final Font FONT_AUTHOR = new Font(Font.HELVETICA, 11, Font.BOLD, new Color(0x1a, 0x73, 0xe8));
    private static final Font FONT_DATE   = new Font(Font.HELVETICA, 9, Font.ITALIC, Color.GRAY);
    private static final Font FONT_BODY   = new Font(Font.HELVETICA, 10, Font.NORMAL, Color.BLACK);
    private static final Font FONT_ATT    = new Font(Font.HELVETICA, 9, Font.ITALIC, new Color(0x55, 0x55, 0x55));

    private final MateraApiService materaApiService;

    public TopicPdfService(MateraApiService materaApiService) {
        this.materaApiService = materaApiService;
    }

    /** Result of a PDF generation: the PDF path and any attachments saved as separate files. */
    public record PdfResult(Path pdfPath, List<AttachmentFile> separateAttachments) {}

    /** A non-image attachment saved separately alongside the PDF. */
    public record AttachmentFile(long docId, String name, Path localPath) {}

    /**
     * Generates a PDF for the given topic into {@code dir}.
     */
    public PdfResult generate(Topic topic, Path dir) throws IOException {
        String titlePart = topic.title() != null && !topic.title().isBlank()
                ? " - " + sanitizeFilename(topic.title()) : "";
        Path pdfPath = dir.resolve("topic-" + topic.id() + titlePart + ".pdf").toAbsolutePath();
        Path attDir = dir.resolve("attachments");
        List<AttachmentFile> separateAttachments = new ArrayList<>();

        Document doc = new Document();
        try (FileOutputStream fos = new FileOutputStream(pdfPath.toFile())) {
            PdfWriter.getInstance(doc, fos);
            doc.open();

            // Title
            Paragraph title = new Paragraph(topic.title() != null ? topic.title() : "(no title)", FONT_TITLE);
            title.setSpacingAfter(4);
            doc.add(title);

            // Metadata
            String publishedAt = topic.published_at() != null ? topic.published_at().format(DATE_FMT) : "";
            doc.add(new Paragraph("Published: " + publishedAt, FONT_META));
            if (topic.author() != null) {
                doc.add(new Paragraph("Author: " + topic.author().full_name(), FONT_META));
            }

            doc.add(new Chunk(new LineSeparator(1f, 100f, Color.LIGHT_GRAY, org.openpdf.text.Element.ALIGN_CENTER, -2)));

            // Messages
            List<Message> messages = topic.messages();
            if (messages != null) {
                for (Message msg : messages) {
                    addMessage(doc, msg, attDir, separateAttachments);
                    doc.add(new Chunk(new LineSeparator(0.5f, 100f, Color.LIGHT_GRAY, org.openpdf.text.Element.ALIGN_CENTER, -2)));
                }
            }

            // Must be called while fos is still open so the PDF trailer and xref table are written
            doc.close();

        } catch (DocumentException ex) {
            throw new IOException("Failed to generate PDF for topic " + topic.id(), ex);
        }

        return new PdfResult(pdfPath, separateAttachments);
    }

    private void addMessage(Document doc, Message msg, Path attDir,
            List<AttachmentFile> separateAttachments) throws IOException, DocumentException {

        String authorName = msg.author() != null ? msg.author().full_name() : "Unknown";
        String date = msg.created_at() != null ? msg.created_at().format(DATE_FMT) : "";

        Paragraph header = new Paragraph();
        header.setSpacingBefore(6);
        header.add(new Chunk(authorName + "  ", FONT_AUTHOR));
        header.add(new Chunk(date, FONT_DATE));
        doc.add(header);

        String content = msg.content();
        if (content != null && !content.isBlank()) {
            for (String block : htmlToTextBlocks(content)) {
                Paragraph p = new Paragraph(block.isEmpty() ? " " : block, FONT_BODY);
                p.setSpacingBefore(2);
                doc.add(p);
            }
        }

        List<eu.materadios.api.Document> documents = msg.documents();
        if (documents != null) {
            for (eu.materadios.api.Document mdoc : documents) {
                addAttachment(doc, mdoc, attDir, separateAttachments);
            }
        }
    }

    private void addAttachment(Document doc, eu.materadios.api.Document mdoc, Path attDir,
            List<AttachmentFile> separateAttachments) throws IOException, DocumentException {

        eu.materadios.api.Document.DocumentFile file = mdoc.file();
        if (file == null || file.url() == null) return;

        String contentType = file.content_type() != null ? file.content_type().toLowerCase() : "";
        String name = mdoc.name() != null ? mdoc.name() : ("attachment-" + mdoc.id());

        if (contentType.startsWith("image/")) {
            try {
                byte[] bytes = materaApiService.downloadFile(file.url());
                Image img = Image.getInstance(bytes);
                img.scaleToFit(450, 350);
                img.setSpacingBefore(4);
                doc.add(img);
                Paragraph caption = new Paragraph(name, FONT_ATT);
                caption.setSpacingAfter(4);
                doc.add(caption);
            } catch (Exception ex) {
                log.warn("Could not embed image '{}' in PDF: {}", name, ex.getMessage());
                doc.add(new Paragraph(">> " + name + " (image — could not embed)", FONT_ATT));
            }
        } else {
            try {
                Files.createDirectories(attDir);
                Path dest = attDir.resolve(sanitizeFilename(name)).toAbsolutePath();
                Files.write(dest, materaApiService.downloadFile(file.url()));
                separateAttachments.add(new AttachmentFile(mdoc.id(), name, dest));
                doc.add(new Paragraph(">> " + name + " (separate file)", FONT_ATT));
            } catch (Exception ex) {
                log.warn("Could not download attachment '{}': {}", name, ex.getMessage());
                doc.add(new Paragraph(">> " + name + " (download failed)", FONT_ATT));
            }
        }
    }

    /**
     * Converts an HTML string into a list of plain-text lines suitable for PDF rendering.
     * Block-level elements (p, div, br, li, etc.) each produce a separate entry.
     * HTML entities are decoded, tags are stripped.
     */
    static List<String> htmlToTextBlocks(String html) {
        List<String> blocks = new ArrayList<>();
        org.jsoup.nodes.Document jsoup = Jsoup.parseBodyFragment(html);
        collectBlocks(jsoup.body(), blocks);
        // Remove trailing empty lines
        while (!blocks.isEmpty() && blocks.get(blocks.size() - 1).isBlank()) {
            blocks.remove(blocks.size() - 1);
        }
        return blocks.isEmpty() ? List.of("") : blocks;
    }

    private static final java.util.Set<String> BLOCK_TAGS = java.util.Set.of(
            "p", "div", "li", "h1", "h2", "h3", "h4", "h5", "h6",
            "blockquote", "pre", "tr", "td", "th", "dt", "dd");

    private static void collectBlocks(Element parent, List<String> blocks) {
        StringBuilder current = new StringBuilder();
        for (Node node : parent.childNodes()) {
            if (node instanceof TextNode tn) {
                current.append(tn.text());
            } else if (node instanceof Element el) {
                String tag = el.tagName().toLowerCase();
                if (tag.equals("br")) {
                    blocks.add(current.toString().strip());
                    current.setLength(0);
                } else if (BLOCK_TAGS.contains(tag)) {
                    // Flush current inline text first
                    if (!current.isEmpty()) {
                        blocks.add(current.toString().strip());
                        current.setLength(0);
                    }
                    collectBlocks(el, blocks);
                    // Blank line after block
                    if (!blocks.isEmpty() && !blocks.get(blocks.size() - 1).isBlank()) {
                        blocks.add("");
                    }
                } else {
                    // Inline element (span, a, strong, em…): recurse inline
                    for (Node child : el.childNodes()) {
                        if (child instanceof TextNode tn) {
                            current.append(tn.text());
                        } else if (child instanceof Element ce) {
                            if (ce.tagName().equalsIgnoreCase("br")) {
                                blocks.add(current.toString().strip());
                                current.setLength(0);
                            } else {
                                current.append(ce.text());
                            }
                        }
                    }
                }
            }
        }
        if (!current.isEmpty()) {
            blocks.add(current.toString().strip());
        }
    }

    private static String sanitizeFilename(String name) {
        String s = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        s = s.replaceAll("_+", "_").strip();
        s = s.replaceAll("^[.]+|[.]+$", "");
        return s.isEmpty() ? "unnamed" : s;
    }
}
