# Materadios

> ⚠️ **This project is ARCHIVED and no longer maintained.**
> It was a personal, local-only tool tied to the private Matera.eu web API, which can change
> at any time without notice. The code is provided as-is, for reference only. No support,
> updates, or bug fixes will be provided.

Materadios is a local Spring Boot application that exports the data of a
[Matera.eu](https://matera.eu) condominium account (co-ownership / *copropriété* management
platform) to your own **Google Drive** and **Gmail**, so you keep a personal, durable archive
of everything: emails, documents, publications, private discussions, and per-owner financial data.

It runs **exclusively on your local machine**. Your Matera credentials and Google credentials
never leave your computer.

---

## What it does

Materadios talks to the Matera private API (`api-core.matera.eu`) using your authenticated
session cookies and mirrors the data into a Google Drive folder (default: `Matera-export`) and,
for emails, into Gmail.

### Features

| Area | What is exported | Destination |
|------|------------------|-------------|
| **Email threads** | Full mailbox threads rebuilt as `.eml` files (with attachments) | Gmail (imported under a label) |
| **Documents** | The building's document tree, files downloaded as-is | Google Drive |
| **Publications** (*topics*) | Each publication + its messages rendered as a PDF | Google Drive |
| **Private topics** | Each private discussion + messages rendered as a PDF | Google Drive |
| **Owners** (*copropriétaires*) | Per-owner financial archive (see below) | Google Drive (`Mes copropriétaires/`) |

It also offers:

- An **auto-export** toggle that polls Matera and exports new email threads as they arrive.
- A simple **web UI** (Bootstrap) with browse tabs, per-item export buttons, bulk export with
  live progress banners, and admin "purge" actions for the local database and files.

### Owner (copropriétaire) export layout

The owner export is **100% API-based** (no browser automation). For each owner a subfolder is
created under `Mes copropriétaires/` containing:

```
owners.csv                          ← all owners, flat list
tenants.csv                         ← all tenants, flat list
{ownerId} - {name}/
  informations.pdf                  ← owner profile rendered as PDF
  compte_principal.pdf              ← full account history
  avance_tresorerie.json            ← cash-advance balances
  charges_recuperables/{year}/
    details.pdf / details.csv       ← recoverable charges (owner level)
    regularization.json             ← person regularization details (raw)
    regularization.csv              ← same, converted to CSV
    lots/{lotId}_{name}.pdf|.csv    ← recoverable charges per lot
  documents/
    appels_de_fonds/                ← fund-call PDFs
    assemblees_generales/           ← general-assembly agendas + minutes
    recapitulatifs_charges/         ← mutation documents
    mandats_prelevement/            ← direct-debit mandate documents
```

---

## Tech stack

- **Java 25**, **Spring Boot 4**
- **Thymeleaf** + Bootstrap 5 for the web UI
- **H2** file database (local, under `./data/`)
- **OpenPDF** for PDF generation, **jsoup** for HTML-to-text, **Jackson 3** for JSON
- **Playwright** — used only for the *initial interactive login* to Matera (opens a browser
  once so you can authenticate; session cookies are then cached and reused)
- Google **Drive** + **Gmail** REST APIs via `google-auth-library`

---

## Prerequisites

- **Java 25** (JDK)
- **Maven** — or use the bundled wrapper (`mvnw` / `mvnw.cmd`)
- **Playwright browser binaries** — installed automatically on first run; the initial Matera
  login opens a real Chromium window
- A **Matera.eu** account (username + password)
- **Google credentials** with access to Drive and Gmail (see below)

---

## Configuration

### 1. `.env` file

Create a `.env` file at the project root (it is git-ignored — never commit it).
See `.env.example` for the template.

```dotenv
MATERA_USERNAME=your_matera_login
MATERA_PASSWORD=your_matera_password
GOOGLE_CREDENTIALS_PATH=/absolute/path/to/google-credentials.json
```

Optional overrides (defaults shown):

```dotenv
# MATERA_BASE_URL=https://app.matera.eu
# MATERA_API_URL=https://api-core.matera.eu
```

The application loads `.env` at startup (searching the current directory, its parents, then your
home directory) and injects the values as system properties.

### 2. Google credentials

`GOOGLE_CREDENTIALS_PATH` must point to a Google credentials JSON file
(service account or OAuth credentials) that the
[`google-auth-library`](https://github.com/googleapis/google-auth-library-java) can read.
The following OAuth scopes are requested:

- `https://www.googleapis.com/auth/drive.file`
- `https://www.googleapis.com/auth/gmail.insert`
- `https://www.googleapis.com/auth/gmail.labels`

### 3. Other settings

Defaults live in `src/main/resources/application.properties` and can be overridden via
environment variables or `.env`:

| Property | Default | Purpose |
|----------|---------|---------|
| `google.drive.root-folder` | `Matera-export` | Drive root folder (auto-created) |
| `gmail.labels.projects-parent` | `Dossiers` | Parent Gmail label for project sub-labels |
| `gmail.labels.migration` | `Migration` | Label applied to every exported email |
| `server.port` | `8080` | HTTP port for the web UI |

---

## Build & run

### Windows (PowerShell)

```powershell
.\mvnw.cmd -U clean package
.\mvnw.cmd spring-boot:run
```

### macOS / Linux

```bash
./mvnw -U clean package
./mvnw spring-boot:run
```

Then open <http://localhost:8080>.

> On the **first** Matera API call the app opens a Chromium window and navigates to the Matera
> sign-in page. Your credentials are filled automatically; complete the login if prompted. The
> session cookies are then captured and saved to `data/matera_cookies.txt` and reused on
> subsequent runs (no browser needed until they expire).

---

## Usage

1. Open the UI at <http://localhost:8080>.
2. Use the **tabs** (Email Threads, Documents, Attachments, Private Topics, Publications) to
   browse what Matera returns, filtered by **Pending** / **On Google**.
3. Export **one item** with its row button, or run a **bulk export** from the top toolbar
   (e.g. *Export all emails*, *Export all documents*, *Export all publications*,
   *Export all owners*). A progress banner shows live status and lets you cancel.
4. Toggle **Auto-export** to have new email threads exported automatically as they appear.
5. The **owner export** writes the per-owner archive described above under
   `Mes copropriétaires/` on Drive (and mirrors it locally under `data/exported/owners/`).

Admin actions (purge database / purge local files) only affect local state — they never delete
anything already uploaded to Google Drive or Gmail.

---

## Data & storage

Everything stays under the project's `data/` directory:

- `data/materadios-db.*` — H2 database (export bookkeeping)
- `data/matera_cookies.txt` — cached Matera session cookies (**secret**, git-ignored)
- `data/exported/` — locally exported files before/after upload

---

## Security notes

- The app is designed to run **only on your local machine**.
- `.env` and `data/matera_cookies.txt` contain secrets and are **git-ignored** — never commit them.
- Credentials are read from environment variables / `.env`; they are never logged in clear text.

---

## License

Released under the **GNU General Public License v3.0**. See [`LICENSE`](LICENSE).
