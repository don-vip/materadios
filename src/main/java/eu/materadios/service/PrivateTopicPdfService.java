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

import org.openpdf.text.Chunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.openpdf.text.Document;
import org.openpdf.text.DocumentException;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.Image;
import org.openpdf.text.Paragraph;
import org.openpdf.text.pdf.PdfWriter;
import org.openpdf.text.pdf.draw.LineSeparator;

import eu.materadios.api.PrivateTopic;

/**
 * Generates a PDF for a Matera private topic, embedding images and referencing
 * non-image attachments as separate files.
 */
@Service
public class PrivateTopicPdfService {

    private static final Logger log = LoggerFactory.getLogger(PrivateTopicPdfService.class);

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(Locale.FRENCH);

    private static final Font FONT_TITLE = new Font(Font.HELVETICA, 16, Font.BOLD, Color.BLACK);
    private static final Font FONT_META = new Font(Font.HELVETICA, 10, Font.ITALIC, Color.GRAY);
    private static final Font FONT_AUTHOR = new Font(Font.HELVETICA, 11, Font.BOLD, new Color(0x1a, 0x73, 0xe8));
    private static final Font FONT_DATE = new Font(Font.HELVETICA, 9, Font.ITALIC, Color.GRAY);
    private static final Font FONT_BODY = new Font(Font.HELVETICA, 10, Font.NORMAL, Color.BLACK);
    private static final Font FONT_ATT = new Font(Font.HELVETICA, 9, Font.ITALIC, new Color(0x55, 0x55, 0x55));

    private final MateraApiService materaApiService;

    public PrivateTopicPdfService(MateraApiService materaApiService) {
        this.materaApiService = materaApiService;
    }

    /** Result of a PDF generation: the PDF path and any attachments saved as separate files. */
    public record PdfResult(Path pdfPath, List<AttachmentFile> separateAttachments) {}

    /** A non-image attachment saved separately alongside the PDF. */
    public record AttachmentFile(long docId, String name, Path localPath) {}

    /**
     * Generates a PDF for the given topic into {@code dir}, downloading images inline
     * and saving other attachments into {@code dir/attachments/}.
     *
     * @param topic the full private topic (with messages and documents)
     * @param dir   directory where the PDF (and the attachments sub-directory) will be written
     * @return the path to the generated PDF and the list of separate attachments
     */
    public PdfResult generate(PrivateTopic topic, Path dir) throws IOException {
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

            // Created at + participants
            String createdAt = topic.created_at() != null ? topic.created_at().format(DATE_FMT) : "";
            doc.add(new Paragraph("Created: " + createdAt, FONT_META));

            if (topic.author() != null) {
                doc.add(new Paragraph("Author: " + topic.author().full_name(), FONT_META));
            }
            if (topic.recipients() != null && !topic.recipients().isEmpty()) {
                StringBuilder sb = new StringBuilder("Recipients: ");
                for (int i = 0; i < topic.recipients().size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(topic.recipients().get(i).full_name());
                }
                doc.add(new Paragraph(sb.toString(), FONT_META));
            }

            doc.add(new Chunk(new LineSeparator(1f, 100f, Color.LIGHT_GRAY, Element.ALIGN_CENTER, -2)));

            // Messages
            List<PrivateTopic.PrivateMessage> messages = topic.messages();
            if (messages != null) {
                for (PrivateTopic.PrivateMessage msg : messages) {
                    addMessage(doc, msg, attDir, separateAttachments);
                    doc.add(new Chunk(new LineSeparator(0.5f, 100f, Color.LIGHT_GRAY, Element.ALIGN_CENTER, -2)));
                }
            }

            // Must be called while fos is still open so the PDF trailer and xref table are written
            doc.close();

        } catch (DocumentException ex) {
            throw new IOException("Failed to generate PDF for topic " + topic.id(), ex);
        }

        return new PdfResult(pdfPath, separateAttachments);
    }

    private void addMessage(Document doc, PrivateTopic.PrivateMessage msg, Path attDir,
            List<AttachmentFile> separateAttachments) throws IOException, DocumentException {

        // Author + date header
        String authorName = msg.author() != null ? msg.author().full_name() : "Unknown";
        String date = msg.created_at() != null ? msg.created_at().format(DATE_FMT) : "";

        Paragraph header = new Paragraph();
        header.setSpacingBefore(6);
        header.add(new Chunk(authorName + "  ", FONT_AUTHOR));
        header.add(new Chunk(date, FONT_DATE));
        doc.add(header);

        // Body text — content is HTML, parse it to plain text blocks
        String content = msg.content();
        if (content != null && !content.isBlank()) {
            for (String block : TopicPdfService.htmlToTextBlocks(content)) {
                Paragraph p = new Paragraph(block.isEmpty() ? " " : block, FONT_BODY);
                p.setSpacingBefore(2);
                doc.add(p);
            }
        }

        // Attachments
        List<PrivateTopic.MessageDocument> documents = msg.documents();
        if (documents != null) {
            for (PrivateTopic.MessageDocument mdoc : documents) {
                addAttachment(doc, mdoc, attDir, separateAttachments);
            }
        }
    }

    private void addAttachment(Document doc, PrivateTopic.MessageDocument mdoc, Path attDir,
            List<AttachmentFile> separateAttachments) throws IOException, DocumentException {

        eu.materadios.api.Document.DocumentFile file = mdoc.file();
        if (file == null || file.url() == null) {
            return;
        }

        String contentType = file.content_type() != null ? file.content_type().toLowerCase() : "";
        String name = mdoc.name() != null ? mdoc.name() : ("attachment-" + mdoc.id());

        if (contentType.startsWith("image/")) {
            // Embed image inline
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
            // Download as a separate file and note it in the PDF
            try {
                Files.createDirectories(attDir);
                String filename = sanitizeFilename(name);
                Path dest = attDir.resolve(filename).toAbsolutePath();
                byte[] bytes = materaApiService.downloadFile(file.url());
                Files.write(dest, bytes);
                separateAttachments.add(new AttachmentFile(mdoc.id(), name, dest));
                doc.add(new Paragraph(">> " + name + " (separate file)", FONT_ATT));
            } catch (Exception ex) {
                log.warn("Could not download attachment '{}': {}", name, ex.getMessage());
                doc.add(new Paragraph(">> " + name + " (download failed)", FONT_ATT));
            }
        }
    }

    private static String sanitizeFilename(String name) {
        String s = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        s = s.replaceAll("_+", "_").strip();
        s = s.replaceAll("^[.]+|[.]+$", "");
        return s.isEmpty() ? "unnamed" : s;
    }
}
