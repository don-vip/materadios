package eu.materadios.service;

import java.awt.Color;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.openpdf.text.Chunk;
import org.openpdf.text.Document;
import org.openpdf.text.DocumentException;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;
import org.openpdf.text.pdf.draw.LineSeparator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import eu.materadios.api.Exercice;
import eu.materadios.api.Lot;
import eu.materadios.api.Owner;
import eu.materadios.api.Tenant;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Exports all owner (copropriétaire) data to local disk and Google Drive.
 *
 * <p>This service is <b>pure API + cookies</b> — it does not drive a browser. Every export is
 * produced either from data already returned by {@link MateraApiService} or by downloading a
 * file from a Matera URL with the authenticated cookie header.
 *
 * <p>Layout under "Mes copropriétaires" on Drive (mirrored on local disk):
 * <pre>
 *   owners.csv
 *   tenants.csv
 *   {ownerId} - {name}/
 *     informations.pdf            ← owner fields rendered as PDF (from API data)
 *     compte_principal.pdf        ← full account history PDF
 *     avance_tresorerie.json      ← cash advance balances
 *     charges_recuperables/{year}/
 *       details.pdf               ← recoverable charges (owner-level)
 *       details.csv
 *       regularization.json       ← person regularization details (raw)
 *       regularization.csv        ← same, transformed to CSV
 *       lots/{lotId}_{name}.pdf   ← recoverable charges per lot
 *       lots/{lotId}_{name}.csv
 *     documents/
 *       appels_de_fonds/          ← fund call PDFs
 *       assemblees_generales/     ← AG agendas + minutes
 *       recapitulatifs_charges/   ← mutation documents
 *       mandats_prelevement/      ← direct-debit mandate documents
 * </pre>
 */
@Service
public class OwnerExportService {

    private static final Logger log = LoggerFactory.getLogger(OwnerExportService.class);

    private static final Font FONT_TITLE   = new Font(Font.HELVETICA, 14, Font.BOLD, Color.BLACK);
    private static final Font FONT_SECTION = new Font(Font.HELVETICA, 11, Font.BOLD, new Color(0x1a, 0x73, 0xe8));
    private static final Font FONT_LABEL   = new Font(Font.HELVETICA, 9,  Font.BOLD, Color.DARK_GRAY);
    private static final Font FONT_VALUE   = new Font(Font.HELVETICA, 9,  Font.NORMAL, Color.BLACK);
    private static final Font FONT_META    = new Font(Font.HELVETICA, 8,  Font.ITALIC, Color.GRAY);

    // ─── Status ──────────────────────────────────────────────────────────────────

    public record Status(
            boolean running,
            String phase,
            String currentStep,
            int ownersProcessed,
            int totalOwners,
            long errorsCount,
            String lastError,
            Instant startedAt,
            Instant finishedAt) {
        static final Status IDLE = new Status(false, "idle", null, 0, 0, 0, null, null, null);
    }

    private final AtomicReference<Status> currentStatus = new AtomicReference<>(Status.IDLE);
    private final AtomicBoolean           cancelRequested = new AtomicBoolean(false);
    private final AtomicBoolean           running         = new AtomicBoolean(false);

    /** Drive folder ID cache: "parentId/name" → Drive folder ID. */
    private final Map<String, String> driveFolderCache = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();

    // ─── Dependencies ─────────────────────────────────────────────────────────────

    private final MateraApiService api;
    private final GoogleService    google;

    public OwnerExportService(MateraApiService api, GoogleService google) {
        this.api    = api;
        this.google = google;
    }

    // ─── Public API ───────────────────────────────────────────────────────────────

    public Status getStatus() { return currentStatus.get(); }

    public synchronized boolean start() {
        if (running.get()) return false;
        running.set(true);
        cancelRequested.set(false);
        driveFolderCache.clear();
        currentStatus.set(new Status(true, "running", "Starting…", 0, 0, 0, null, Instant.now(), null));
        Thread.ofVirtual().name("owner-export").start(this::run);
        return true;
    }

    public void cancel() { cancelRequested.set(true); }

    // ─── Main loop ────────────────────────────────────────────────────────────────

    private void run() {
        Path rootDir   = Paths.get("data", "exported", "owners").toAbsolutePath();
        Instant started = currentStatus.get().startedAt();

        try {
            Files.createDirectories(rootDir);

            // Fetch reference data via API (also establishes auth / cookies)
            step("Loading data…");
            List<Owner>    owners    = api.getOwners();
            List<Tenant>   tenants   = api.getTenants();
            List<Exercice> exercices = api.getExercices();
            progress(0, owners.size());

            // Global exports
            step("Generating owners.csv…");
            exportOwnersCsv(rootDir, owners);

            step("Generating tenants.csv…");
            exportTenantsCsv(rootDir, tenants);

            // Per-owner exports
            int processed = 0;
            for (Owner owner : owners) {
                if (cancelRequested.get()) break;

                String folderName = sanitize(owner.id() + " - " + owner.full_name());
                Path   ownerDir   = rootDir.resolve(folderName);
                Files.createDirectories(ownerDir);

                step("Owner " + owner.full_name() + "…");
                try {
                    exportOneOwner(owner, ownerDir, exercices);
                } catch (Exception ex) {
                    log.error("Owner export error for {}", owner.id(), ex);
                    addError(owner.full_name() + ": " + ex.getMessage());
                }

                processed++;
                progress(processed, owners.size());
            }

        } catch (Exception ex) {
            log.error("Owner export — fatal error", ex);
            Status s = currentStatus.get();
            currentStatus.set(new Status(false, "failed", ex.getMessage(),
                    s.ownersProcessed(), s.totalOwners(), s.errorsCount() + 1,
                    ex.getMessage(), started, Instant.now()));
            running.set(false);
            return;
        }

        String finalPhase = cancelRequested.get() ? "cancelled" : "done";
        Status s = currentStatus.get();
        currentStatus.set(new Status(false, finalPhase, s.currentStep(),
                s.ownersProcessed(), s.totalOwners(), s.errorsCount(),
                s.lastError(), started, Instant.now()));
        running.set(false);
    }

    // ─── Global exports ───────────────────────────────────────────────────────────

    private void exportOwnersCsv(Path rootDir, List<Owner> owners) throws IOException {
        Path dest = rootDir.resolve("owners.csv");
        StringBuilder sb = new StringBuilder();
        sb.append(csvRow("id", "full_name", "email", "phone_number", "address", "role",
                "status", "type", "lots", "main_account_balance", "work_fund_balance"));
        for (Owner o : owners) {
            String lots = o.lots() == null ? "" :
                    o.lots().stream().map(Lot::name).collect(Collectors.joining("; "));
            String mainBal  = o.main_account()      != null ? String.valueOf(o.main_account().balance())      : "";
            String fundBal  = o.work_fund_account() != null ? String.valueOf(o.work_fund_account().balance()) : "";
            sb.append(csvRow(
                    String.valueOf(o.id()), o.full_name(), o.email(), o.phone_number(),
                    o.full_address(), o.visible_role(), o.status(), o.type(),
                    lots, mainBal, fundBal));
        }
        Files.writeString(dest, sb.toString(), StandardCharsets.UTF_8);
        uploadToOwnersDrive(dest, new String[0]);
        log.info("owners.csv written ({} rows)", owners.size());
    }

    private void exportTenantsCsv(Path rootDir, List<Tenant> tenants) throws IOException {
        Path dest = rootDir.resolve("tenants.csv");
        StringBuilder sb = new StringBuilder();
        sb.append(csvRow("id", "full_name", "email", "phone_number", "address", "status", "type", "lots"));
        for (Tenant t : tenants) {
            String lots = t.lots() == null ? "" :
                    t.lots().stream().map(Lot::name).collect(Collectors.joining("; "));
            sb.append(csvRow(
                    String.valueOf(t.id()), t.full_name(), t.email(), t.phone_number(),
                    t.full_address(), t.status(), t.type(), lots));
        }
        Files.writeString(dest, sb.toString(), StandardCharsets.UTF_8);
        uploadToOwnersDrive(dest, new String[0]);
        log.info("tenants.csv written ({} rows)", tenants.size());
    }

    // ─── Per-owner orchestration ──────────────────────────────────────────────────

    private void exportOneOwner(Owner owner, Path ownerDir, List<Exercice> exercices) throws IOException {
        long id = owner.id();
        String base = api.getApiBaseUrl();
        String ownerFolder = sanitize(owner.id() + " - " + owner.full_name());

        // 1. Informations (from API → PDF)
        step(owner.full_name() + " — informations.pdf");
        exportOwnerInfoPdf(ownerDir.resolve("informations.pdf"), owner);
        uploadToOwnersDrive(ownerDir.resolve("informations.pdf"), new String[]{ownerFolder});

        // 2. Full account history PDF (no date params = complete history)
        step(owner.full_name() + " — account history");
        downloadAndUpload(base + "/api/owners/" + id + "/download_history.pdf",
                ownerDir.resolve("compte_principal.pdf"), new String[]{ownerFolder});

        // 3. Cash advance balances (JSON)
        step(owner.full_name() + " — cash advances");
        downloadAndUpload(base + "/api/v1/cash_advances/balances_for_owner?owner_id=" + id,
                ownerDir.resolve("avance_tresorerie.json"), new String[]{ownerFolder});

        // 4. Recoverable charges per exercice (owner-level + per lot)
        step(owner.full_name() + " — recoverable charges");
        exportRecoverableCharges(owner, ownerDir, ownerFolder, exercices);

        // 5. Documents (4 categories)
        step(owner.full_name() + " — documents");
        exportOwnerDocuments(owner, ownerDir, ownerFolder);
    }

    /**
     * Downloads recoverable-charges details for each exercice: owner-level PDF + CSV, the raw
     * "person regularization" JSON plus a CSV derived from it, and per-lot PDF + CSV.
     * Exercices with no data for this owner are skipped (the endpoints return 404).
     */
    private void exportRecoverableCharges(Owner owner, Path ownerDir, String ownerFolder,
            List<Exercice> exercices) {
        long id = owner.id();
        String base = api.getApiBaseUrl();

        for (Exercice ex : exercices) {
            if (cancelRequested.get()) break;
            String year = sanitize(ex.year() != null ? ex.year() : String.valueOf(ex.id()));
            long eid = ex.id();
            Path yearDir = ownerDir.resolve("charges_recuperables").resolve(year);
            String[] sub = {ownerFolder, "charges_recuperables", year};

            // Owner-level PDF + CSV (same URL used for "total" and "global" views)
            boolean gotPdf = downloadAndUpload(
                    base + "/api/v1/exercices/" + eid + "/recoverable_charges_details.pdf?owner_id=" + id,
                    yearDir.resolve("details.pdf"), sub);
            boolean gotCsv = downloadAndUpload(
                    base + "/api/v1/exercices/" + eid + "/recoverable_charges_details.csv?owner_id=" + id,
                    yearDir.resolve("details.csv"), sub);

            // Person regularization details: store raw JSON, then transform to CSV ourselves
            JsonNode regul = downloadJson(
                    base + "/api/v1/exercices/" + eid
                            + "/person_regularization_details.json?person_id=" + id + "&person_type=Owner",
                    yearDir.resolve("regularization.json"), sub);
            if (regul != null) {
                String csv = jsonToCsv(regul);
                if (!csv.isBlank()) {
                    try {
                        Path csvDest = yearDir.resolve("regularization.csv");
                        Files.writeString(csvDest, csv, StandardCharsets.UTF_8);
                        uploadToOwnersDrive(csvDest, sub);
                    } catch (IOException e) {
                        log.debug("regularization.csv write failed for owner {} exercice {}: {}",
                                id, year, e.getMessage());
                    }
                }
            }

            // Skip per-lot work if this exercice has no data for the owner at all
            if (!gotPdf && !gotCsv && regul == null) continue;

            // Per-lot PDF + CSV
            if (owner.lots() != null) {
                String[] lotSub = {ownerFolder, "charges_recuperables", year, "lots"};
                Path lotsDir = yearDir.resolve("lots");
                for (Lot lot : owner.lots()) {
                    if (cancelRequested.get()) break;
                    String lotName = sanitize(lot.id() + "_"
                            + (lot.name() != null && !lot.name().isBlank() ? lot.name() : lot.number()));
                    downloadAndUpload(
                            base + "/api/v1/exercices/" + eid + "/recoverable_charges_details.pdf?lot_id=" + lot.id(),
                            lotsDir.resolve(lotName + ".pdf"), lotSub);
                    downloadAndUpload(
                            base + "/api/v1/exercices/" + eid + "/recoverable_charges_details.csv?lot_id=" + lot.id(),
                            lotsDir.resolve(lotName + ".csv"), lotSub);
                }
            }
        }
    }

    /**
     * Downloads the owner's documents from four list endpoints. For each category the raw JSON
     * listing is stored, then every file URL found inside it is downloaded.
     */
    private void exportOwnerDocuments(Owner owner, Path ownerDir, String ownerFolder) {
        long id = owner.id();
        String base = api.getApiBaseUrl();
        Path docsDir = ownerDir.resolve("documents");

        record Category(String name, String url) { }
        List<Category> categories = List.of(
                new Category("appels_de_fonds",
                        base + "/api/v1/fund_calls?api_options%5Bowner_id%5D=" + id
                                + "&filters%5Bgenerated%5D=true"
                                + "&includes%5Bfund_call_pdfs%5D%5Bpdf%5D%5Bfile%5D=true"),
                new Category("assemblees_generales",
                        base + "/api/v1/assemblies?filters%5Bstatus%5D%5B%5D=agenda_sent"
                                + "&filters%5Bstatus%5D%5B%5D=in_progress&filters%5Bstatus%5D%5B%5D=done"
                                + "&filters%5Bstatus%5D%5B%5D=minutes_proof_read"
                                + "&filters%5Bstatus%5D%5B%5D=minutes_signed"
                                + "&filters%5Bstatus%5D%5B%5D=minutes_sent"
                                + "&includes%5Bagenda%5D%5Bfile%5D=true&includes%5Bminutes%5D%5Bfile%5D=true"
                                + "&owner_id=" + id),
                new Category("recapitulatifs_charges",
                        base + "/api/v1/mutations?filters%5Bseller_id%5D=" + id
                                + "&includes%5Bdocuments%5D%5Bfile%5D=true"),
                new Category("mandats_prelevement",
                        base + "/api/v1/direct_debit_mandates/active?includes%5Bdocument%5D=file&owner_id=" + id));

        for (Category cat : categories) {
            if (cancelRequested.get()) break;
            Path catDir = docsDir.resolve(cat.name());
            String[] sub = {ownerFolder, "documents", cat.name()};

            JsonNode listing = downloadJson(cat.url(), catDir.resolve("_list.json"), sub);
            if (listing == null) continue;

            List<FileRef> files = new ArrayList<>();
            collectFiles(listing, null, files);

            LinkedHashSet<String> usedNames = new LinkedHashSet<>();
            int idx = 0;
            for (FileRef fref : files) {
                if (cancelRequested.get()) break;
                String ext = extensionOf(fref.url(), ".pdf");
                String baseName = sanitize(fref.name() != null ? fref.name() : cat.name() + "_" + idx);
                if (baseName.toLowerCase().endsWith(ext)) {
                    baseName = baseName.substring(0, baseName.length() - ext.length());
                }
                String fileName = baseName + ext;
                int dup = 2;
                while (!usedNames.add(fileName)) {
                    fileName = baseName + "_" + dup++ + ext;
                }
                downloadAndUpload(fref.url(), catDir.resolve(fileName), sub);
                idx++;
            }
            log.info("Owner {} — {} : {} file(s)", id, cat.name(), files.size());
        }
    }

    // ─── JSON helpers ──────────────────────────────────────────────────────────────

    private record FileRef(String url, String name) { }

    /**
     * Recursively walks a JSON tree collecting every {@code "file": { "url": ... }} object.
     * The nearest enclosing object's name/title is used to name the file.
     */
    private void collectFiles(JsonNode node, String inheritedName, List<FileRef> out) {
        if (node == null || node.isNull()) return;
        if (node.isArray()) {
            for (JsonNode el : node) {
                collectFiles(el, inheritedName, out);
            }
            return;
        }
        if (!node.isObject()) return;

        String name = firstText(node, "name", "title", "label", "display_name", "filename", "reference");
        String effective = name != null ? name : inheritedName;

        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if ("file".equals(key) && value != null && value.isObject()) {
                JsonNode urlNode = value.get("url");
                String url = urlNode != null && !urlNode.isNull() ? urlNode.asString() : null;
                if (url != null && !url.isBlank()) {
                    out.add(new FileRef(url, effective));
                    continue;
                }
            }
            collectFiles(value, effective, out);
        }
    }

    /** Transforms an arbitrary JSON response into a CSV (best effort). */
    private String jsonToCsv(JsonNode root) {
        JsonNode data = root;
        if (data.isObject() && data.has("result")) {
            data = data.get("result");
        }

        // Locate the array of rows
        JsonNode array = null;
        if (data.isArray()) {
            array = data;
        } else if (data.isObject()) {
            if (data.has("results") && data.get("results").isArray()) {
                array = data.get("results");
            } else {
                for (Map.Entry<String, JsonNode> e : data.properties()) {
                    if (e.getValue().isArray()) {
                        array = e.getValue();
                        break;
                    }
                }
            }
        }

        // No array → render a single object as a two-column key/value table
        if (array == null) {
            if (!data.isObject()) return "";
            StringBuilder sb = new StringBuilder(csvRow("key", "value"));
            for (Map.Entry<String, JsonNode> e : data.properties()) {
                sb.append(csvRow(e.getKey(), scalar(e.getValue())));
            }
            return sb.toString();
        }

        // Union of keys across all row objects, preserving first-seen order
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        for (JsonNode row : array) {
            if (row.isObject()) {
                for (Map.Entry<String, JsonNode> e : row.properties()) {
                    columns.add(e.getKey());
                }
            }
        }
        if (columns.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        sb.append(csvRow(columns.toArray(new String[0])));
        for (JsonNode row : array) {
            if (!row.isObject()) continue;
            String[] values = new String[columns.size()];
            int i = 0;
            for (String col : columns) {
                JsonNode v = row.get(col);
                values[i++] = (v == null || v.isNull()) ? "" : scalar(v);
            }
            sb.append(csvRow(values));
        }
        return sb.toString();
    }

    private static String scalar(JsonNode v) {
        if (v == null || v.isNull()) return "";
        return (v.isObject() || v.isArray()) ? v.toString() : v.asString();
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String k : keys) {
            JsonNode v = node.get(k);
            if (v != null && !v.isNull()) {
                String s = v.asString();
                if (s != null && !s.isBlank()) return s;
            }
        }
        return null;
    }

    // ─── Download helpers ──────────────────────────────────────────────────────────

    /**
     * Downloads a URL with the authenticated cookie, writes it to {@code dest} and uploads it
     * to Drive. Returns false (and logs at debug) on any failure — e.g. a 404 for an exercice
     * the owner has no data for.
     */
    private boolean downloadAndUpload(String url, Path dest, String[] driveSubPath) {
        try {
            byte[] bytes = api.downloadFile(url);
            if (bytes == null || bytes.length == 0) return false;
            Files.createDirectories(dest.getParent());
            Files.write(dest, bytes);
            uploadToOwnersDrive(dest, driveSubPath);
            return true;
        } catch (IOException e) {
            log.debug("Download skipped {} → {}: {}", url, dest.getFileName(), e.getMessage());
            return false;
        }
    }

    /**
     * Like {@link #downloadAndUpload} but also parses the downloaded bytes as JSON and returns
     * the tree (or null on failure).
     */
    private JsonNode downloadJson(String url, Path dest, String[] driveSubPath) {
        try {
            byte[] bytes = api.downloadFile(url);
            if (bytes == null || bytes.length == 0) return null;
            Files.createDirectories(dest.getParent());
            Files.write(dest, bytes);
            uploadToOwnersDrive(dest, driveSubPath);
            return mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.debug("JSON download skipped {} → {}: {}", url, dest.getFileName(), e.getMessage());
            return null;
        }
    }

    private static String extensionOf(String url, String fallback) {
        try {
            String path = url.split("\\?")[0];
            int slash = path.lastIndexOf('/');
            String last = slash >= 0 ? path.substring(slash + 1) : path;
            int dot = last.lastIndexOf('.');
            if (dot > 0 && dot < last.length() - 1) {
                String ext = last.substring(dot).toLowerCase();
                if (ext.length() <= 6 && ext.matches("\\.[a-z0-9]+")) return ext;
            }
        } catch (Exception ignored) {
            // fall through
        }
        return fallback;
    }

    // ─── Owner info PDF (OpenPDF from API data) ────────────────────────────────────

    private void exportOwnerInfoPdf(Path dest, Owner owner) throws IOException {
        Document doc = new Document();
        try (FileOutputStream fos = new FileOutputStream(dest.toFile())) {
            PdfWriter.getInstance(doc, fos);
            doc.open();

            doc.add(new Paragraph(owner.full_name(), FONT_TITLE));
            doc.add(new Paragraph(owner.visible_role() != null ? owner.visible_role() : "", FONT_META));
            doc.add(new Chunk(new LineSeparator(1f, 100f, Color.LIGHT_GRAY, Element.ALIGN_CENTER, -2)));

            // Contact
            section(doc, "Contact");
            row(doc, "Email",     owner.email());
            row(doc, "Téléphone", owner.phone_number());
            row(doc, "Adresse",   owner.full_address());
            row(doc, "Date de naissance", owner.birth_date() != null ? owner.birth_date().toString() : "");

            // Identity
            section(doc, "Identité");
            row(doc, "Type",   owner.type());
            row(doc, "Statut", owner.status());
            row(doc, "Rôle",   owner.visible_role());
            if (owner.entity_leader_name() != null)
                row(doc, "Représentant", owner.entity_leader_name());

            // Lots
            if (owner.lots() != null && !owner.lots().isEmpty()) {
                section(doc, "Lots");
                for (Lot lot : owner.lots()) {
                    row(doc, lot.name() != null ? lot.name() : "Lot " + lot.id(),
                            "n°" + lot.number() + (lot.area() != null ? "  |  " + lot.area() + " m²" : ""));
                }
            }

            // Comptes
            section(doc, "Comptes");
            if (owner.main_account() != null)
                row(doc, "Compte principal", owner.main_account().full_title()
                        + "  |  Solde : " + owner.main_account().balance());
            if (owner.work_fund_account() != null)
                row(doc, "Fonds travaux", owner.work_fund_account().full_title()
                        + "  |  Solde : " + owner.work_fund_account().balance());

            // Preferences
            if (owner.preferences() != null) {
                section(doc, "Préférences");
                row(doc, "Réception courrier appels de fonds",
                        String.valueOf(owner.preferences().fund_calls_letter_reception()));
                row(doc, "Adresse valide pour appels de fonds",
                        String.valueOf(owner.preferences().valid_address_for_fund_calls()));
            }

            // Mandat prélèvement
            if (owner.active_or_canceled_direct_debit_mandate() != null) {
                Owner.ActiveOrCanceledDirectDebitMandate m = owner.active_or_canceled_direct_debit_mandate();
                section(doc, "Mandat de prélèvement");
                row(doc, "État",   m.state());
                row(doc, "IBAN",   m.iban_code());
                row(doc, "BIC",    m.bic_code());
                row(doc, "Titulaire", m.full_name());
            }

            doc.close();
        } catch (DocumentException ex) {
            throw new IOException("PDF owner info failed", ex);
        }
    }

    private static void section(Document doc, String title) throws DocumentException {
        Paragraph p = new Paragraph(title, FONT_SECTION);
        p.setSpacingBefore(8);
        p.setSpacingAfter(2);
        doc.add(p);
    }

    private static void row(Document doc, String label, String value) throws DocumentException {
        if (value == null || value.isBlank()) return;
        PdfPTable t = new PdfPTable(new float[]{2f, 5f});
        t.setWidthPercentage(100);
        t.setSpacingBefore(1);
        PdfPCell lc = new PdfPCell(new Phrase(label, FONT_LABEL));
        lc.setBorder(0); lc.setPaddingBottom(3);
        PdfPCell vc = new PdfPCell(new Phrase(value, FONT_VALUE));
        vc.setBorder(0); vc.setPaddingBottom(3);
        t.addCell(lc); t.addCell(vc);
        doc.add(t);
    }

    // ─── Drive upload helpers ─────────────────────────────────────────────────────

    /**
     * Uploads a local file to Drive under "Mes copropriétaires / subPath[0] / subPath[1] / …".
     * Missing subPath means directly under "Mes copropriétaires".
     * Silently skips if the file doesn't exist or Drive upload fails.
     */
    private void uploadToOwnersDrive(Path localFile, String[] subPath) {
        if (!Files.exists(localFile)) return;
        try {
            String folderId = getOrCreateFolderPath(subPath);
            google.uploadFileToDrive(localFile.toString(), folderId, null, null);
        } catch (Exception e) {
            log.warn("Drive upload failed for {}: {}", localFile.getFileName(), e.getMessage());
        }
    }

    /**
     * Returns the Drive folder ID at "Mes copropriétaires / parts[0] / parts[1] / …",
     * creating missing folders as needed.
     */
    private String getOrCreateFolderPath(String[] parts) {
        final String ROOT_NAME = "Mes copropriétaires";
        String current = drivePathCached(google.getRootDriveFolderId(), ROOT_NAME);
        for (String part : parts) {
            current = drivePathCached(current, part);
        }
        return current;
    }

    private String drivePathCached(String parentId, String name) {
        return driveFolderCache.computeIfAbsent(
                parentId + "/" + name,
                _ -> google.getOrCreateDriveFolder(name, parentId));
    }

    // ─── CSV / filename utilities ─────────────────────────────────────────────────

    private static String csvRow(String... values) {
        return Arrays.stream(values)
                .map(v -> {
                    if (v == null) return "\"\"";
                    return "\"" + v.replace("\"", "\"\"").replace("\n", " ").replace("\r", "") + "\"";
                })
                .collect(Collectors.joining(",")) + "\n";
    }

    private static String sanitize(String name) {
        if (name == null) return "unnamed";
        String s = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_")
                       .replaceAll("_+", "_").strip();
        s = s.replaceAll("^[.]+|[.]+$", "");
        return s.isEmpty() ? "unnamed" : (s.length() > 100 ? s.substring(0, 100) : s);
    }

    // ─── Status helpers ───────────────────────────────────────────────────────────

    private void step(String text) {
        Status s = currentStatus.get();
        currentStatus.set(new Status(s.running(), s.phase(), text, s.ownersProcessed(),
                s.totalOwners(), s.errorsCount(), s.lastError(), s.startedAt(), s.finishedAt()));
    }

    private void progress(int processed, int total) {
        Status s = currentStatus.get();
        currentStatus.set(new Status(s.running(), s.phase(), s.currentStep(), processed, total,
                s.errorsCount(), s.lastError(), s.startedAt(), s.finishedAt()));
    }

    private void addError(String error) {
        Status s = currentStatus.get();
        currentStatus.set(new Status(s.running(), s.phase(), s.currentStep(), s.ownersProcessed(),
                s.totalOwners(), s.errorsCount() + 1, error, s.startedAt(), s.finishedAt()));
    }
}
