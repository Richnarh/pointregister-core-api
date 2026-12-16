# Demo data

Every local start of the API makes sure the database has complete, realistic organisations for trying Point
Register by hand and for testing it under load: **Ridgeview Group (Demo)**, as the Bluekios API does with its demo
shops, a second organisation it trades with (**Harbourline Logistics (Demo)**), and **load-test organisations** with
many branches, people and assets. Each part is built once and left alone afterwards; a database built on an earlier
start gets only the parts added since (maintenance, the books, transfers ...). It is built at start-up through the API's own services, so codes, the asset ledger,
holds, approvals and evidence are exactly what the app writes when people use it. Nothing here depends on the
machine it was made on: it needs only the repository, JDK 25 and PostgreSQL 16.

- **When:** on every start with the `local` profile (the default when no profile is set), and with the `demo`
  profile. Never with `staging` or `prod`, and not in the tests.
- **Where:** your usual local database (`asset`): the demo is an organisation of its own and changes nothing else
  there. A database of its own (`asset_demo`, step 3) is easier to throw away and rebuild.
- **Off:** set `DEMO_DATA=false` for a start without it (data already built stays).

## On a fresh machine

1. **Install** JDK 25 and PostgreSQL 16 (with `psql`), and clone the repository.
2. **Create the roles and the main database** once, as the PostgreSQL superuser:

   ```powershell
   psql -U postgres -f scripts/db/create-roles.sql
   ```

   It creates `asset_owner` (runs the migrations), `asset_app` (the API; no BYPASSRLS), `asset_platform` and
   `asset_readonly`, with the local passwords `asset_owner_local`, `asset_app_local`, `asset_platform_local` and
   `asset_readonly_local` (the defaults of the `local` profile), and the database `asset`.
3. **Optional: a separate demo database.** Skip this step to put the demo into `asset`. Otherwise:

   ```powershell
   psql -U postgres -f scripts/db/create-demo-database.sql
   ```

4. **Start the API** (Flyway creates the tables on the first start, then the demo is built; it takes a minute or
   two):

   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-25.0.5.8-hotspot"   # wherever JDK 25 is
   $env:DB_NAME = "asset_demo"   # leave this out to use your usual "asset" database
   .\mvnw spring-boot:run
   ```

   On Linux or macOS: `./mvnw spring-boot:run` (add `DB_NAME=asset_demo` for the separate database).

   The log ends with `Demo data ready in N s: Ridgeview Group (Demo) (… assets)`. The API is then on
   http://localhost:8080/api/v1 (Swagger UI: http://localhost:8080/api/v1/swagger-ui.html).

### The settings

The `local` profile has a default for everything, so on a standard set-up nothing is needed (only `DB_NAME` for a
separate demo database). Set the others when your machine differs:

| Variable | Default (local profile) | What |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `local` | the profile; `local` builds the demo |
| `DEMO_DATA` | `true` | `false`: no demo on this start |
| `DEMO_RIDGEVIEW_EXTRA_ASSETS` | `400` | assets added to Ridgeview on top of the first ~60 |
| `DEMO_LOAD_ORGS` | `3` | load-test organisations (`0` for none) |
| `DEMO_LOAD_BRANCHES` | `30` | branches in each (divisions, branches and sub-branches) |
| `DEMO_LOAD_ASSETS` | `2000` | assets in each |
| `DEMO_LOAD_MEMBERS` | `25` | members in each |
| `DB_HOST` | `localhost` | PostgreSQL host |
| `DB_PORT` | `5432` | PostgreSQL port |
| `DB_NAME` | `asset` | the database: `asset_demo` for the demo |
| `DB_USERNAME` | `asset_app` | the API's role |
| `DB_PASSWORD` | `asset_app_local` | its password |
| `DB_MIGRATION_USERNAME` | `asset_owner` | the role Flyway migrates as (same host, port and database) |
| `DB_MIGRATION_PASSWORD` | `asset_owner_local` | its password |
| `PLATFORM_DB_USERNAME` / `PLATFORM_DB_PASSWORD` | `asset_platform` / `asset_platform_local` | the platform console's connection (same URL) |
| `PORT` | `8080` | the API's port |
| `CLIENT_URL`, `APP_WEB_URL` | `http://localhost:4200,http://localhost:4330` / `http://localhost:4200` | the web app's address (CORS, links in emails) |
| `STORAGE_PROVIDER` | `local` | uploaded files on local disk (`storage.local.dir`) |
| `MAIL_HOST`, `MAIL_PORT` | `localhost`, `1025` | Mailpit, optional: codes are also logged with the local profile |

### The web app

Point the web app at this API: its `public/config.json` holds the API's URL (see the web app's README), e.g.
`http://localhost:8080/api/v1`, and the API's `CLIENT_URL` must be the web app's address.

## Who is who

Every demo member signs in with the password **`Ridgeview-Demo-2026`** (set in `DemoSeeder.PASSWORD`; demo data only).
Their emails are verified and none has two-factor sign-in, so they sign in at once.

| Email | Name | Role | Reach |
|---|---|---|---|
| `owner@ridgeview.test` | Ama Owusu | Owner | everything |
| `admin@ridgeview.test` | Kwame Asante | Admin | every branch and sector |
| `manager@ridgeview.test` | Efua Mensah | Asset manager | every branch and sector |
| `finance@ridgeview.test` | Yaw Boateng | Finance | every branch and sector |
| `auditor@ridgeview.test` | Akosua Darko | Auditor | every branch and sector |
| `kumasi.officer@ridgeview.test` | Kofi Adjei | Field officer | Kumasi Campus and Kumasi Annex only |
| `tema.storekeeper@ridgeview.test` | Kojo Frimpong | Field officer | Tema Depot only |
| `teacher@ridgeview.test` | Abena Owusu-Ansah | Viewer | Kumasi branches, Education sector only |
| `sales.officer@ridgeview.test` | Akua Sarpong | Field officer | Takoradi Office only |
| `leaver.it@ridgeview.test`, `leaver.sales@`, `leaver.driver@`, `leaver.contract@` | Selorm Kpodo, Nana Yeboah, Ato Quansah, Esi Nyarko | Field officers (Esi: viewer) | their home branch only (the leavers of the General Business pack) |

The tester's own email (`pointregister.demo.tester-email`, locally `richardnarh001@gmail.com`; `DEMO_TESTER_EMAIL`
changes it, empty for none) is added as a second owner of Ridgeview with the same password, on the next start, also
to a demo built earlier. Locally the same email and password are the platform console's admin
(`platform.bootstrap`); the console asks for an authenticator code after the password.

## What is in it

- **Sectors:** Education and General Business, with their template categories and fields; useful lives set on the
  categories used.
- **Branches:** Head office (Accra) with Tema Depot, Kumasi Campus (and Kumasi Annex below it) and Takoradi Office;
  each with a site, buildings and rooms that have codes (e.g. `HQ-102` ICT Room, `KSI-L1` Chemistry Lab).
- **Assets:** about 60, of both sectors, in every branch, with generated codes, costs, suppliers, invoice numbers,
  acquisition and in-service dates of different ages (so every age band shows), conditions, and a photo on most;
  a few have no photo, so **Missing evidence** lists them.
- **Rules:** exits of GHS 5,000 or more need Finance; transfers between branches of GHS 20,000 or more need an Admin;
  every damage report needs a photo, every new asset a photo.
- **Custody:** laptops assigned (two acknowledged, one not), check-outs due in 2 and 30 days, one returned assignment.
- **Moves and condition:** moves within the head office and Kumasi; an air conditioner under repair; a worn shelf.
- **Damage:** an open report (microscope), a resolved one (bunk bed), a major one with the pickup under repair.
- **Third parties:** a generator repairer, the Ghana Standards Authority (calibration), an equipment lessor.
- **Movements:** a completed transfer (head office to Tema), one in transit (Kumasi to the Annex), the generator with
  the repairer, and a high-value pickup transfer waiting for an Admin's approval (requested by the asset manager).
- **Exits:** a scrapped chair (completed), a lab computer sale waiting for Finance, a laptop donation approved by
  Finance, a printer written off as lost.
- **Stock-takes:** Takoradi closed and reconciled (a laptop found in the wrong room, relocated; one not found,
  ignored with a reason), the Annex being counted now (its assets held; one unknown code scanned), and a Tema draft.
- **Reports:** the dashboard, inventory and the reports have all of the above to show. Everything is dated the day
  the demo is built, so the asset flow report from yesterday to today shows 61 additions, the three exits (donated,
  scrapped, lost) and a closing of 58, balanced.

### Added since: more of everything, maintenance, the books, notifications, transfers

- **More branches and people:** Accra East Division (with Madina Office and Spintex Warehouse below it), Cape Coast
  Campus, Ho Clinic, Tamale Office, Sunyani Depot, Koforidua Site Office and Kumasi North Campus, each with rooms;
  field officers for them (`accra.officer@`, `capecoast.officer@`, `north.officer@` (Tamale and Sunyani),
  `kumasi.north.officer@`, `koforidua.officer@`) and a viewer limited to General Business (`ho.nurse@`).
- **More assets:** 400 more (`DEMO_RIDGEVIEW_EXTRA_ASSETS`) of every category of both sectors, of all ages, with
  serial numbers and warranty dates spread over the coming months; their activity: assignments (some acknowledged),
  check-outs (some overdue), moves, condition changes, damage (half resolved), movements between branches (done and in
  transit), exits under the approval threshold, a reconciled count at Koforidua and a count under way at Cape Coast.
- **Maintenance:** technicians `technician@` (every branch) and `tema.technician@` (Tema), their labour rates;
  vendors with service contracts (one ending within 20 days, one expired); two parts stores with spare parts (one
  below its minimum); odometer and running-hours meters with six months of readings; plans by kilometres, by hours,
  quarterly, yearly calibration and a monthly inspection, and the preventive work the scheduler opened from them;
  work orders in every status (closed with costs, with a vendor, waiting for an Admin over GHS 10,000, on hold,
  emergency, cancelled, an improvement completed); fault reports new, converted and dismissed; and corrective work
  spread over the register. Store counts: the head office store's year-end count closed (one filter short, posted
  as an adjustment; one part over, left for a recount) and the Tema store's count under way.
- **The books:** IAS 16, financial year from January, GHS 500 capitalisation threshold, four eyes on runs; category
  defaults with GRA classes; the general ledger mapping with a cost centre per branch; **opening balances** for the
  60 oldest assets imported from the Excel workbook to the cut-over (four months back), with a GHS 0.40 difference
  to the trial balance accepted with a note, and a second file left INVALID to show the report; three months of
  depreciation prepared by `finance@` and posted by `admin@`, this month drafted; an addition, an impairment and its
  partial reversal, a change of useful life and a revaluation of a pickup; disposals executed (a sale), waiting for
  Finance (a pickup at auction), approved (a donation), a draft and a rejected one; the GRA pools' last year computed;
  the first month's journal exported.
- **Notifications and reminders:** the organisation's sender name and sign-off; the date fields tracked (warranty
  ends, next calibration, and any expiry, renewal, insurance or licence date), so the Renewals page lists the dates
  of the coming 90 days and the overdue ones; reminder rules for warranties (90, 30, 7 and 0 days before, texts to
  custodians, Admins told after 14 days overdue), for calibrations (technicians, Admins after 7 days) and for every
  other kind; today's reminders sent as the 06:00 job does, so the bell has something to show; a depreciation run
  waiting for review (`finance@`) and a posted period (`owner@`, `finance@`), three of the owner's notices already
  read; and a delivery log (Settings › Notifications) with delivered and failed emails, texts sent and delivered with
  their cost, one fallen back to email and one failed. The log's rows are records only: their addresses are made up
  and nothing is sent for them. The approvals waiting on the disposals, the maintenance notices and the overdue
  check-outs above also show in the bell.
- **Map (Phase 9):** 150 assets placed around their branch's town (Accra, Tema, Kumasi, Takoradi), two land parcels
  (Kumasi campus land, a Takoradi plot) with their areas, the Tema vehicle yard, the Tema radio mast and the head
  office site.
- **Inspections (Phase 9):** a room check, a health-and-safety inspection and a boundary walk; room checks of a
  dozen assets (one in four failing on broken furniture), a failed safety inspection that reported a fault (an
  extinguisher out of date), and a boundary walk of the Kumasi parcel under way.
- **Bookings (Phase 9):** a wedding rental returned last week with a GHS 150 damage charge, a funeral rental out
  now, a youth camp confirmed for next week (with a second request for the same days left unconfirmed), and a
  cancelled booking.
- **Customer sites (Phase 9):** three outlets (Adum Cold Store and Kejetia Mini Mart in Kumasi, Osu Corner Shop in
  Accra) with assets placed under agreements; a quarterly audit of the Adum store with one asset not found; a
  recovery asked for at Kejetia (the outlet closing); and one asset collected back from Osu.
- **Biological assets (Phase 9):** the school farm at the Kumasi annex: two laying flocks, a goat herd and a
  tilapia pond opened three months ago with their values; deaths, sales of spent hens, a purchase of pullets, a
  transfer between the flocks, kidding, a partial fish harvest, a flock count that found fewer birds, and this
  month's valuations at market prices less costs to sell.
- **More of the Phase 9 blocks (volume, for testing):** added once on top of the above, with dates spread over the
  past months. It leaves the first 120 assets to the other parts. When too few others are free (for example with
  `DEMO_RIDGEVIEW_EXTRA_ASSETS=0`), it registers its own assets: about 110 coolers and freezers for the outlets, and
  up to 48 event-hire items for the rentals:
  - **Map:** every asset placed around its branch's town. Each town also gets four land parcels (`ACC/LC/0101` and
    on), a car park and a loading yard, a radio mast, two outlets, a training centre and two boreholes: some fifty
    features in all.
  - **Customer sites:** thirty outlets across the towns (`KSI-OUT-101` and on), two of them closed. Some 100 assets
    are placed under agreements (`AGR-2026-101` and on), most with a deposit. Up to three audits per site, about one
    asset in twelve not found. Recoveries are asked for at a few sites, assets are back from others, and two are
    lost (now missing).
  - **Bookings:** sixteen kits of 1–3 free assets, booked back to back from four months ago to six weeks ahead:
    several hundred bookings. Past ones are returned (about one in seven with a damage charge, some back late) or
    cancelled. Up to ten are out now. Future ones are confirmed, requested or cancelled. Customers and purposes vary
    (weddings, funerals, church harvests, conferences).
  - **Inspections:** nine checklists:
    - room checks: classroom safety walk, kitchen hygiene;
    - asset checks: generator weekly check, vehicle pre-trip, ICT, lab, fire safety, furniture condition;
    - land: boundary walk.

    Several hundred inspections over four months: 1–3 of each of some 320 assets, six of every room, and three of
    every land parcel. About nine in ten are completed (a few failing; a failed fire-safety extinguisher reports a
    fault), the rest in progress or cancelled.
  - **Biological assets:** twelve more groups opened six months ago:
    - poultry: broilers, layers, guinea fowl;
    - livestock: pigs, cattle, sheep, rabbits;
    - fish: a tilapia pond, catfish tanks;
    - crops and trees: a cassava field, a teak plantation;
    - other: an apiary.

    Each month brings births or growth, purchases, deaths, sales and harvests, plus a month-end count (now and then
    a few short) and a valuation at a drifting market price. One cull, and one transfer between the fish groups.
- **Transfers between organisations:** both organisations verified and in the directory. Harbourline
  (`owner@harbourline.test`, `admin@`, `manager@`, `finance@`, `port.officer@`; the same password) has two port
  offices and 100 assets. Ridgeview sold it two items (completed: scanned out and in), handed over two more (in
  transit), has a draft to it, and has a donation from Harbourline waiting to be accepted.

- **General Business pack (Phase 9):**
  - **Store stock:** 14 Lenovo laptops and 10 Samsung phones at the head office, 6 mesh chairs and 4 cordless drills at
    Tema, in store for staff requests.
  - **Equipment requests:** 24 from staff at every branch (`sales.officer@` and `teacher@` included):
    - submitted, some past the day they were needed;
    - approved, one partly issued (2 of 3 laptops);
    - ordered, with the day expected;
    - fulfilled from the store stock (issued to the requester);
    - declined with a reason, and cancelled.
  - **Insurance:** seven policies:
    - all risks on the office assets (renewal due in two months);
    - last year's motor policy on the Tema pickups, expired and renewed (the renewal ends within a month);
    - fire and perils on the Tema depot;
    - electronic equipment on the new laptops, starting in ten days;
    - goods in transit, due for renewal with no assets;
    - a cancelled burglary cover.

    Seven claims: settled (with the excess off), approved, under assessment, rejected, withdrawn and just lodged.
    Most Education assets have no cover, so the uncovered list has plenty in it.
  - **Leaver clearance:**
    - Nana Yeboah: cleared two months ago, everything returned, with its certificate;
    - Selorm Kpodo: leaving on Friday, with a laptop returned, a laptop handed to Akua Sarpong, a phone lost and
      charged GHS 1,200, and a phone still out;
    - Ato Quansah: past his last day with nothing settled yet;
    - Esi Nyarko: cancelled (contract extended).

### Sector pack pilots (Phase 9)

One pilot organisation per sector pack, on the pack's pilot list (put there through the platform console's
connection, as the platform team would), with the pack enabled: its categories, fields (expiry dates tracked),
evidence rules, maintenance plans (paused until set going), code pattern and features. Each has three branches with
rooms, ten members and 120 assets (`DEMO_PACK_PILOT_ASSETS` through `pointregister.demo.pack-pilot-assets`) with their
activity. Sign in as `owner@<sector>.pilot.test`, for example `owner@fleet.pilot.test`, `owner@real-estate.pilot.test`,
`owner@public-sector.pilot.test` or `owner@rental-events.pilot.test`, with the demo password. Needs the platform
connection (`platform.datasource.*`, set in the local profile); without it the pilots are left out.

The Fleet pilot (`owner@fleet.pilot.test`) also has the Fleet pack's own features in use: eight drivers (one licence
expired, one expiring within two weeks), two months of trips and fuel on up to twelve vehicles with rising odometers
(so consumption, cost per km and the plans by kilometres have something to show), a trip under way, and three
accidents with their damage reports (one with an injury, one with a third party).

The Real Estate pilot (`owner@real-estate.pilot.test`) has four properties (Cantonments Court, Airport Residential
Towers, East Legon Gardens, Labone Mews), each with two blocks, two floors and three units a floor; leases on three units in four (one overdue, a few
ending within two months), tenant links on ten of them with four tenants' faults in the fault inbox, building services
placed in the blocks, and the document vault (title deeds, site plans, permits, valuations, insurance, and fire
certificates about to expire).

The Healthcare pilot (`owner@healthcare.pilot.test`) has its devices in departments (Outpatients to Wards) with
calibration due dates (some overdue, some this month); three biomedical vendors, two under contract with response and
completion targets; two months of breakdowns repaired by them (two per device, up to 200; some past their target, four devices still
down); and a calibration with its certificate for every other device (up to 80) with their certificates. Uptime by department, the calibration schedule and vendor service levels all
have data.

The Manufacturing pilot (`owner@manufacturing.pilot.test`) has its machines classed A (one in five), B and C on four
production lines; a plant spares store with forty parts (some below their minimum); a parts list of three to six lines
on every machine; a 50,000-cycle lubrication plan per production category and a month of daily counter readings on
every machine with a counter (so the plans have raised work orders); and two months of breakdowns, more on the A
machines, with parts issued from the store, three A machines still down.

The Mining pilot (`owner@mining.pilot.test`) has its machines with fleet numbers (EX-, HT-, LD-...) and classes, two
months of daily engine hours on each; an engine and a transmission fitted to each heavy machine (up to thirty), some
near or past their expected life and some rebuilt once before; two months of breakdowns with their downtime, a few
machines still down; and moves on the lowbed from the head office pit to the north pit, some received (one machine
driven the last stretch) and some still on the road.

The Banking pilot (`owner@banking.pilot.test`) has an IT estate across its three branches: 36 laptops and desktops with
their holders (a few unencrypted with customer data, a few out of support, three with no holder), six core banking and
branch servers, nine firewalls and switches (one given a server's address), fourteen phones, eight printers and ten
ATMs; eight software licences (Microsoft 365, the core banking system, antivirus, the database, backups, Acrobat,
FortiCare, Bloomberg) with their seats given to devices and people, one expiring within the month and one expired;
and eight old laptops wiped (overwritten, purged or shredded) with their certificates and evidence. The CISD report
has all of it.

The Public Sector pilot (`owner@public-sector.pilot.test`) has its register in the PFM Act's classes with funding
sources (GoG, IGF, DACF, donor) and embossed numbers: its pilot assets classed, and more of each class (26 GV vehicles
and motorbikes, land with titles and gazettes, office blocks and bungalows, feeder roads, markets and boreholes, refuse
trucks, desktops, photocopiers and a hundred items of furniture); GV plates with one plate on two vehicles and lapsed
insurance and roadworthy on a few; two rounds of embossing checks (last year's on half, this year's on a third, with
mismatches, illegible and missing numbers); last year's board of survey approved with its auction, scrap and write-off
disposals raised as drafts; and this year's board under way.

The Land pilot (`owner@land.pilot.test`) has a family land bank around Koforidua: sixty parcels with their boundaries
(a few not yet surveyed, a few whose recorded area disagrees with the survey), tenure, use and GhanaPost addresses;
leases to lessees (some ending within months, two expired) with two years of ground rent and rates paid and some
overdue; eight suits with their hearings (adjourned into the coming weeks, one judgment given); patrols over the year
with encroachments found (a kiosk, farming, sand winning, a fence, dumping), warning letters served and some resolved
with the police; and each parcel's indenture, site plan, title and searches.

The Religious pilot (`owner@religious.pilot.test`) has its faith tree (Headquarters, two Areas, four Districts, twelve
Local assemblies); some sixty gifts from twenty donors (instruments, sound, pews, projectors, a bus) with letters of
appreciation to most of them; chapels, mission houses and plots, most vested in the trustees; chairs, canopies and
tables for hire with four months of hires (paid, half paid or owed) and some to come; three postings with the
ministers' items handed over; and five trustees, a lease of a chapel hall approved and a sale awaiting their vote.

The Agriculture pilot (`owner@agriculture.pilot.test`, Northern Grains Farm, Tamale) has fourteen fields (four
irrigated for rice) with their area, soil and crop; fifteen machines (tractors, combine harvesters, sprayers, implements,
pumps), some shared with a cooperative; two years of seasons on every field (main and dry, last year's harvested with
yields, this year's planted with a few still standing past their harvest day, some planted late, one abandoned, next
year's planned), each with its tasks booked on the machines (past tasks done with their hours, a few left overdue);
tractors lent to partners at GHS 450 a day; and eight herds, flocks and ponds with a year of births, purchases,
deaths, sales, monthly counts and quarterly valuations.

The Hospitality pilot (`owner@hospitality.pilot.test`, Coastline Beach Hotel, Cape Coast) has two wings: the Beach
wing at the head office (three floors of eight rooms) and the Garden wing at the branch (two floors of six). Rooms are
standard, deluxe, family, executive and suites, each with its beds, TV, air conditioner, a minibar in the better rooms
and a safe in the suites; a few TVs are broken and a few beds worn. Room checklists cover the past fortnight: most
passed, one in six recent ones failed (towels short, a remote missing, the minibar raided), every seventh room is due
with none yet, and a few are under way. Each wing has a linen store with eight lots (sheets, pillowcases, duvet covers,
towels, bath mats, bathrobes, pool towels) at their par levels, with six months of discards, purchases and month-end
counts (every third lot now below par). There are fifty guests' damage charges over six months: TVs with their damage
reports, linen taken off the count, carpets and mattresses. The older ones are paid, the recent ones on the bill or
open, and a couple were waived.

The Retail pilot (`owner@retail.pilot.test`, Akwaaba Beverages Distribution, Kumasi) serves 48 outlets on four sales
routes (two from the head office, two from the branch), each with its representative. Every outlet is a RETAIL customer
site with its profile: provision shops, spot bars, chop bars, mini marts, kiosks, wholesalers, filling station shops,
guest houses and cold stores, audited every 30, 60 or 90 days. Most outlets have one to three coolers, chest freezers,
display racks or draught dispensers, placed five to nine months ago. A few have none yet. Each asset has six months of
cases sold:
- Most sell above their minimum monthly volume.
- Every fifth slides below it for the last four months.
- A few sold nothing for three months.
- Some have no figures yet, and the month just gone is not in for every outlet.

Field audits run through those months:
- Most outlets were audited on time, some are now overdue, and every seventh has never been audited.
- Now and then an asset was not found.

Some outlets have a recovery asked for (some overdue), some have an asset back from servicing, and two assets were lost
in burglaries. The recovery desk therefore has candidates of every reason: not found, below the minimum, nothing sold.

The Rental and Events pilot (`owner@rental-events.pilot.test`, Kente Events Rentals, Accra) hires out lots and single
items. A lot is one asset with its quantity, like 200 white plastic chairs, gold chiavari chairs, banquet and rectangular
tables, 10 x 20 ft canopies, ivory table cloths, chair covers with gold sashes, chafing dishes or glass tumblers. The single
items are a marquee, PA systems, LED light sets, a stage platform and two generators. Each has its day rate, deposit and
replacement cost a piece. Six months of weddings, funerals, naming ceremonies, harvests, launches and parties were booked
on them, one every one to three days:
- Most came back on time and whole through a return inspection.
- One in six came back one to three days late and is charged the day rates for each day late.
- Some lots came back short or with damaged pieces: missing pieces are charged at the replacement cost and taken off the
  lot's quantity; damaged ones are charged at half of it. Now and then a single item came back damaged.
- One in ten was charged for cleaning by hand.

Older charges were taken from the deposit, invoiced and paid by MoMo, or waived for regular customers; the last month's
are mostly still open or invoiced. Some hires are out now, a few from the last three weeks are overdue, the next fortnight
is booked (some only requested, one in twelve cancelled), and the two generators stand idle. Its general stock is just six
delivery vans, so the utilisation page is about the hire kit.

The Telecom pilot (`owner@telecom.pilot.test`, Sunrise Towers Ghana, Sunyani) has four racks (two 42U racks in its
Sunyani data centre, one nearly full; a 24U exchange cabinet and a 12U street cabinet) with core routers, switches,
firewalls, an OLT, DWDM shelves, patch panels, servers and storage mounted at their units, front, rear or full depth;
fourteen microwave links and transmission nodes at its tower sites; vendor support on all of them ended, ending within
months, years away or not recorded, with up to eighteen plans (replace, extend support, retire, accept the risk), a few
carried out; and 150 items of customer equipment (fibre ONTs, Wi-Fi and LTE routers, decoders), 130 of them at homes
and shops around Sunyani, Techiman, Berekum and Dormaa with the customer's account, address and position: contracts
running, ending within the month, ended and overdue, thirteen recoveries asked for (some past due), twenty-one recovered and
five lost (the recovered ones back in store with the twenty that never went out).

The Energy pilot (`owner@energy.pilot.test`, Volta LPG and Power, Ho) has fuel stations at Ho, Kpando and Aflao (four
pumps and three underground tanks each), two LPG bullets at each with their transfer lines, standby gensets, fire
equipment, four tankers and sixty LPG cylinders (some at a school kitchen); their certificates (GSA calibrations of the
pumps, NPA licences and fire certificates of the tanks, pressure tests, EPA permits and NPA licences of the bullets,
EPA permits and insurance of the gensets, tanker insurance, pressure tests of forty cylinders and the lines, and a
weights and measures seal on two pumps), a third of them renewed with the old one kept, some expiring within 60 days
and some expired, each expiry also on the asset's tracked date; two HSE checklists (a forecourt walk and an LPG storage
check) with a round on a tank at each station (monthly) and on each bullet (weekly or fortnightly), four months of
their inspections with a few rounds left overdue; corrective actions from the failed items, most done within the
week, the recent ones open and some past their date; and four actions raised on their own (one critical and overdue).

The NGO pilot (`owner@ngo.pilot.test`, Savannah Water Trust, Bolgatanga) has four donors (Global Water Fund, Northern
Light Foundation, Sahel Health Partnership and the Kassena-Nankana Community Trust) and six grants in US dollars, Swiss
francs and cedis: one closed (the office set-up, its donor's approval not needed), one ended two months ago (Clean water
for Bongo), one ending within 45 days (the School WASH programme) and three running. Each grant's purchases are on the
register in its currency, bought during its period and carrying its donor, grant number and project: boreholes and
solar pumps for named communities, a Hilux (60% funded, the rest from the trust), motorbikes, water test kits,
handwashing stations, tablets, Land Cruisers, clinic kits, an ultrasound, laptops and office furniture; the pilot's
general stock is spread over the running grants. The donor's approvals: the Bongo boreholes and pumps approved for
handover and handed to Bongo District Assembly (completed, with its certificate), the WASH pick-up's sale refused, two
broken tablets approved for disposal and not yet disposed of, and the first three Builsa South boreholes still awaiting
the donor, in a draft handover to their water committees that cannot complete until the approval comes. The closed
grant's desks and chairs went to a partner university without one.

The Education pilot (`owner@education.pilot.test`, Lakeside Academy, Winneba) has two schools (the head office and its
second branch), each with 60 pupils in JHS 1, JHS 2 and JHS 3 (admission number, class and guardian; pupils never sign
in), and three terms: last term (ended three weeks before this one began), this term (its return day two days before
it ends) and next term. Each school lends 15 pupil laptops (donor-funded, Bright Futures Education Trust), keeps six
GES tablets, and has a textbook set of 24 copies for mathematics, English and integrated science in each class
(capitation grant and PTA), a projector (school funds) and desk sets (PTA and the old students' association), so the
funding report shows every source and the pilot's general stock as "Not recorded". Last term ten JHS 3 pupils at each
school borrowed laptops and all came back: one lost (a charge paid with a receipt; the laptop is missing), one with a
cracked screen (in poor condition, its charge waived), one nine days late (its charge still open); the JHS 1
mathematics set went to the whole class and came back with one copy lost (charged, open; the set is down to 23
copies). This term every class has its mathematics and English sets, eight JHS 3 pupils have laptops (two overdue on
their own early return day for the mock exams), a pupil owes for a broken chair, and one JHS 1 pupil at each school
has left after handing their books back.

The Construction pilot (`owner@construction.pilot.test`, Meridian Civil Works, Tema) owns its plant: two excavators,
a wheel loader, a grader, a roller, a mobile crane, a tower crane, a telehandler, two mixers, a generator, a compressor,
three tippers, a site pick-up, scaffolding lots and a mobile tower, a lot of steel props, two cabins and a total station,
each with its internal and hire-out rates. It has four projects: the Takoradi road rehabilitation and the Harbour View
office block running (with their plant allocated; the Komatsu excavator transferred from the road to the office block's
basement a month ago), a classroom block planned, and the Spintex warehouse completed six months ago with its plant
released back to the yard. Plant hired in from two suppliers: a 130 t crane (weekly rate, off hired), a dozer (monthly,
overdue for off-hire), a concrete pump (daily, due off in two days) and a lighting tower (no off-hire day yet). Four
weeks of daily plant sheets (no Sundays) for the owned plant and the hired dozer, pump and lighting tower, with the CAT
320 broken down for three days and the mobile crane mostly standing idle. Statutory examinations: the mobile crane
passed, the tower crane passed with defects and is due again within the month, the telehandler failed ten days ago
(it cannot go to another project until it passes), the compressor's pressure test, the generator's electrical test,
and weekly scaffold inspections, lot B's last one overdue.

### Subscriptions and billing (Phase 10)

Every sector has a price on Starter (GHS 150 a month), Growth (GHS 400) and Enterprise (GHS 1,200); yearly is ten
months. Three coupons: WELCOME20 (20% off one invoice), PUBLIC15 (15% off Public Sector for three renewals) and
SCHOOLS100 (GHS 100 off Education every month). The billing history of six pilots was made by the renewal job itself,
run on each past renewal day:

- **Lakeside Academy** (`owner@education.pilot.test`): Education on Growth and Fleet on Starter, monthly by card, so
  Fleet gets the 10% second-sector discount (GHS 535.00 a month). Seven renewals paid; the third was paid two days
  late after a failed charge.
- **Meridian Civil Works** (`owner@construction.pilot.test`): Construction on its trial, ending in five days.
- **Coastline Beach Hotel** (`owner@hospitality.pilot.test`): the latest renewal is four days overdue, so Hospitality
  is in grace.
- **Kente Events Rentals** (`owner@rental-events.pilot.test`): the latest renewal is twenty days overdue, past the
  14-day grace, so Rental and Events is read only.
- **Savannah Water Trust** (`owner@ngo.pilot.test`): pays by bank transfer; last month is paid and this month's invoice
  is open, due 14 days after it was issued.
- **Ho Municipal Assembly** (`owner@public-sector.pilot.test`): Public Sector yearly on Enterprise with PUBLIC15; the
  yearly renewal forty days ago is paid.

The other organisations keep their sectors' trials. Their lines are billed once a trial ends.

Payments of those invoices (Settings, Billing, Payments; each one that went through has a receipt PDF):

- **Lakeside Academy:** the first renewal paid at checkout with a Visa ending 4081, saved as the default card and
  charged on every renewal since; the third renewal's charge was declined (Insufficient Funds) and paid two days later.
  An expired Mastercard ending 5060 is still on file. Paystack's events for each charge are in `webhook_event`.
- **Ho Municipal Assembly:** the yearly renewal paid by MTN mobile money.
- **Coastline Beach Hotel:** past renewals paid by card at checkout; the overdue one has a mobile money attempt that
  timed out and a renewal link still waiting.
- **Kente Events Rentals:** past renewals by Telecel Cash; the overdue one's payment link was declined.
- **Savannah Water Trust:** bank transfers marked paid by the platform, with the bank's reference.

Online payments need Paystack test keys (`PAYSTACK_SECRET_KEY`, `PAYSTACK_PUBLIC_KEY`); without them checkout answers
503 and the demo's payments are only on record.

### API keys (Phase 11)

Settings, API keys. Each key acts as its own service member, with a role and scopes:

- **Ridgeview:**
  - "Power BI reporting": Viewer; register, finance and reports read.
  - "SAP ERP sync": Asset manager; register and movements write, finance read; 300 requests a minute; only from
    196.216.0.0/16; expires in a year.
  - "Old helpdesk connector": Field officer; maintenance write; revoked five weeks ago.
- **Lakeside Academy:** "School MIS sync": Asset manager; register write and sectors read.

Each key has 30 days of hourly usage and about ten logged requests a day. Most are 200s and 201s, with some 404s and
422s, one scope refusal (403) and a burst over the rate limit (429) a week ago.

The keys themselves are random and never shown. To call the API, create a key in the app and send it as
`Authorization: Bearer pr_live_...`.

### Privacy (Act 843)

- Every Ridgeview member has accepted the terms and privacy policy in force (the owner also the terms and DPA for the
  organisation); two members agreed to product news.
- Four requests about personal data under **Settings → Data requests**: an access request due in 5 days, a correction
  in progress, an objection 2 days overdue (on the platform console's overdue list) and a deletion done last month.

### Load-test organisations

`DEMO_LOAD_ORGS` organisations (3 by default) named after made-up Ghanaian businesses with "(Load test)", each with
`DEMO_LOAD_BRANCHES` branches in divisions and sub-branches, rooms in every branch, `DEMO_LOAD_MEMBERS` members
(admin, managers, finance, auditor, field officers for one to three branches, technicians, viewers limited to a
sector), `DEMO_LOAD_ASSETS` assets with the same activity as above, maintenance plans and work, three posted months
of depreciation, some disposals, tracked dates with reminder rules and today's reminders. Sign in as `owner@load1.test`, `owner@load2.test` ... with the demo password.
Building them takes several minutes on the first start; the log counts the assets as they go in. Set
`DEMO_LOAD_ORGS=0` for none, or smaller numbers for a quicker first start.

When something in a part is refused (an asset held by an open movement, a rule), the log says so and the rest goes
on; a part that fails outright is logged and the next part is still built.

## Starting again

- Every later start finds `owner@ridgeview.test` and leaves the demo as it is (the log says so), so the data is
  never doubled, and what you changed in it while trying the app stays.
- To rebuild it from scratch in a separate `asset_demo`: stop the API, then

  ```powershell
  psql -U postgres -c "DROP DATABASE asset_demo WITH (FORCE)"
  ```

  ```powershell
  psql -U postgres -f scripts/db/create-demo-database.sql
  ```

  and start the API again. In your usual `asset` database the demo cannot be removed on its
  own (the asset ledger and audit log are append-only), so to rebuild it there, recreate that database, or use
  `asset_demo` instead.
- If a start stops part way (the log says `Demo data failed`, with the reason), rebuild it the same way: a half-made
  demo is not completed on the next start.
- Uploaded demo photos stay in the local storage folder after the database is dropped; delete them by hand if you
  care (`storage.local.dir`).

## Webhooks (Phase 11)

`DemoWebhooks`, once per organisation. The addresses are under `.example`, which never resolves, so a waiting
delivery keeps failing when the worker tries it. Secrets are random: rotate one in the app to see a secret.

- Ridgeview: "SAP ERP" (asset.created, moved, disposed), healthy, a dozen deliveries that succeeded and one disposal
  FAILED after 8 tries (500); "Helpdesk" (work_order.closed, asset.transferred), failing since yesterday, a delivery
  PENDING after 3 tries (a timeout, then 503 twice).
- Lakeside Academy (the education pilot): "School MIS" (asset.created, asset.transferred), healthy; "Old MIS", turned
  off by hand.
- Hardening (V95), added once each, also to a demo seeded before it:
  - Ridgeview "Data warehouse" takes the new events. It sends 2 deliveries at a time and leaves out imported assets.
  - Its stock-take result SUCCEEDED.
  - Its November depreciation is PENDING with 2 deferrals: the receiver answered 429 with Retry-After twice.
  - Its journal export FAILED (502) five days ago, then a bulk resend delivered it yesterday (`redeliveryOf` set, same
    event id).
  - Lakeside "Parent portal" was turned off as GONE after a 410.

## Pricing changes (V102)

- **Ho Municipal Assembly** (Public Sector, Enterprise, yearly): an agreed price of GHS 11,000 a year for every sector,
  ref ORD-2025-007, discounts allowed (its PUBLIC15 coupon still applies), ending in 25 days: its renewals read
  "agreed price, ref ORD-2025-007" and the 30-day `PRICE_AGREEMENT_ENDING` notice is out.
- **Lakeside Academy**: FOUNDING30 applied by the platform (its next renewal reads "Founding customer, 30% off (month 1
  of 12)"); a sent manual invoice (setup and import GHS 1,200, 250 QR labels at GHS 6.50 less GHS 125) and a draft for
  custom work (GHS 4,500) only the console sees.
- **Enquiries**: four, one NEW (Tema Port Logistics, Enterprise), one CONTACTED, one QUOTED (Lakeside, signed in) and
  one LOST.
- The one-off charge catalogue keeps its seed with no prices: the demo invoices send their unit prices.
