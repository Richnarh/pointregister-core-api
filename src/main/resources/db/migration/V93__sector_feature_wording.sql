-- The plain-language wording of each sector feature (MAP, PUPIL_LOANS, ...): a title and a sentence the public
-- landing page shows for the codes a sector's template lists (sector.features). Global, not tenant data: the API
-- reads it (GET /sector-features, public), and only the platform console changes it (PUT /platform/sector-features/{code}).
--
-- The landing page's own copy (the sector guide's heading and intro, more later) is kept the same way, by key.
--
--   sector_feature  code (one of SectorFeatures.KNOWN), title (1-80), description (1-300), sort order, active
--   landing_text    key (sectors.title, ...), value (1-80 for a key ending .eyebrow or .title, 1-400 otherwise)

CREATE TABLE sector_feature (
    code         text PRIMARY KEY CHECK (code ~ '^[A-Z][A-Z0-9_]{1,39}$'),
    title        text NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 80),
    description  text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 300),
    sort_order   integer NOT NULL DEFAULT 0,
    is_active    boolean NOT NULL DEFAULT true,
    version      bigint NOT NULL DEFAULT 0,
    created_at   timestamptz NOT NULL DEFAULT now(),
    created_by   text,
    updated_at   timestamptz,
    updated_by   text
);

-- the wording the landing page carried (checked against the sector packs), in the order of SectorFeatures.KNOWN
INSERT INTO sector_feature (code, title, description, sort_order) VALUES
    ('MAP', 'Map of your sites', 'See every branch, site and asset location on a map, and open what is there.', 10),
    ('BOOKINGS', 'Bookings', 'Reserve shared equipment, rooms and vehicles ahead, and see what is booked when.', 20),
    ('INSPECTIONS', 'Inspections and checklists', 'Run scheduled checks with your own checklists, and keep what was found with the asset.', 30),
    ('BIOLOGICAL_ASSETS', 'Animals, crops and plantations', 'Keep livestock, flocks and tree crops on the register, with births, deaths and sales changing the count.', 40),
    ('THIRD_PARTY_SITES', 'Assets at other sites', 'Track what sits at a customer''s or partner''s premises, and who is responsible for it.', 50),
    ('FUEL_LOG', 'Fuel log', 'Record every fill with litres, cost and odometer, and spot vehicles using too much.', 60),
    ('DRIVERS', 'Drivers and licences', 'Assign drivers to vehicles and get reminded before their licences expire.', 70),
    ('TRIP_LOG', 'Trip log', 'Log trips with purpose, distance and driver, for every vehicle.', 80),
    ('ACCIDENT_REPORTS', 'Accident reports', 'Record accidents with the injuries, police report and other party, and follow the insurance claim.', 90),
    ('TRACKER', 'Tracker and dashcam details', 'Keep each vehicle’s tracker ID and dashcam alongside its record.', 100),
    ('PROPERTY_TREE', 'Properties, buildings and units', 'Organise your estate as properties, buildings, floors and units, each with what is in it.', 110),
    ('TENANT_FAULTS', 'Tenant fault reporting', 'Each tenant gets a private link to report faults without an account, and your team takes it from there.', 120),
    ('DOCUMENT_VAULT', 'Document vault', 'Keep titles, indentures, site plans and agreements with the asset they belong to.', 130),
    ('UPTIME_BY_DEPARTMENT', 'Equipment uptime by department', 'See how long critical equipment was down, ward by ward and department by department.', 140),
    ('CALIBRATION', 'Calibration tracking', 'Never miss a calibration: due dates, certificates and reminders for every device.', 150),
    ('VENDOR_SERVICE_LEVELS', 'Vendor service levels', 'Measure how fast service vendors respond and repair against what their contract promises.', 160),
    ('CRITICALITY', 'Criticality ranking', 'Rank assets by how much their failure would hurt, so the critical ones come first.', 170),
    ('CYCLE_MAINTENANCE', 'Maintenance by cycles and hours', 'Service machines after so many cycles or running hours, not just by the calendar.', 180),
    ('PARTS_BY_MACHINE', 'Spare parts by machine', 'Know which spare parts fit which machine, and keep enough in store.', 190),
    ('COMPONENT_LIFE', 'Component life', 'Track engines, transmissions and final drives by hours, and plan changes before they fail.', 200),
    ('SITE_TRANSFERS', 'Transfers between sites', 'Move heavy equipment between pits, quarries and contracts with a full record.', 210),
    ('AVAILABILITY_REPORT', 'Availability report', 'See how much of the time each machine was ready to work, and why it was not.', 220),
    ('IT_ASSETS', 'IT asset detail', 'Hostnames, IP and MAC addresses, operating systems and encryption on every device.', 230),
    ('LICENCES', 'Software licences', 'Track licences and seats, with reminders before they or support contracts expire.', 240),
    ('CISD_REPORT', 'Regulator''s inventory', 'Produce the IT and premises inventory the regulator asks banks and insurers for.', 250),
    ('DATA_WIPE', 'Data wipe on disposal', 'Record the wipe of every device that held data, with its certificate, before it leaves.', 260),
    ('PFM_REGISTER', 'PFM Act asset register', 'Keep the register in the shape the Public Financial Management Act asks for.', 270),
    ('GV_PLATES', 'GV vehicles and embossing', 'Record GV plates and embossed numbers, and check the embossing is still there.', 280),
    ('AUDIT_PACK', 'Auditor-General''s audit pack', 'Produce the schedules and evidence the auditors ask for in one download.', 290),
    ('BOARD_OF_SURVEY', 'Board of survey', 'Run the board of survey, record its findings and dispose of assets as it decides.', 300),
    ('LAND_PARCELS', 'Land parcels and boundaries', 'Record parcels with title, site plan, area, GhanaPost GPS address and boundary coordinates.', 310),
    ('LEASES', 'Leases and ground rent', 'Track lessees, lease periods and ground rent, with reminders when they are due.', 320),
    ('COURT_DATES', 'Court dates', 'Note parcels in litigation and get reminded before each court date.', 330),
    ('ENCROACHMENT', 'Encroachment inspections', 'Inspect parcels for encroachment and record what was found, with photos.', 340),
    ('FAITH_TREE', 'Headquarters to local assembly', 'Organise assets from the headquarters through areas and districts down to each assembly.', 350),
    ('DONATIONS', 'Donated items', 'Record who donated an item and when, and when it was dedicated.', 360),
    ('RENTALS', 'Items for hire', 'Hire out chairs, canopies and halls, with a daily rate, and get them back.', 370),
    ('CLERGY_POSTINGS', 'Clergy postings', 'When a minister is posted elsewhere, see what the mission house holds and hand it over.', 380),
    ('TRUSTEE_APPROVALS', 'Trustee approvals', 'Property vested in the trustees needs their approval before it is moved or disposed of.', 390),
    ('SEASONAL_PLANS', 'Seasonal plans', 'Plan machinery checks and work around the major and minor seasons.', 400),
    ('SHARED_EQUIPMENT', 'Shared equipment', 'Share machinery with other farms or a cooperative, and see who has it.', 410),
    ('ROOM_CHECKLISTS', 'Room checklists', 'Check each room’s contents and condition against its list, room by room.', 420),
    ('GUEST_DAMAGE', 'Guest damage charges', 'Charge a guest for items damaged or missing from their room, with the evidence.', 430),
    ('PAR_STOCK', 'Par stock of linen', 'Keep the right number of sheets and towels per room, and know when to restock.', 440),
    ('OUTLET_ASSETS', 'Equipment at customer outlets', 'Fridges, coolers and displays placed at shops, with the outlet, agreement and sales rep.', 450),
    ('FIELD_AUDITS', 'Field audits', 'Reps visit outlets, scan the equipment and confirm it is there and working.', 460),
    ('RECOVERY', 'Equipment recovery', 'Recover equipment from outlets that close or fall short of their volumes.', 470),
    ('RETURN_INSPECTION', 'Return inspection', 'Inspect every item when it comes back from an event, before it goes out again.', 480),
    ('DAMAGE_CHARGES', 'Damage and loss charges', 'Charge customers for what comes back broken or does not come back.', 490),
    ('UTILISATION', 'Utilisation', 'See which items earn their keep and which sit in the store.', 500),
    ('DONOR_GRANTS', 'Donor and grant funding', 'Tie each asset to the donor, grant and project that paid for it, and the donor share of the cost.', 510),
    ('DONOR_REPORTS', 'Donor reports', 'Give each donor the list of what their money bought, where it is and its condition.', 520),
    ('PROJECT_HANDOVER', 'Project handover', 'Hand assets over to partners or communities when a project ends, with a signed record.', 530),
    ('DONOR_APPROVED_DISPOSAL', 'Donor-approved disposal', 'Assets that need the donor’s consent cannot be disposed of until it is recorded.', 540),
    ('CERTIFICATES', 'Licences and certificates', 'NPA, EPA, fire and pressure-test certificates, with reminders before they expire.', 550),
    ('HSE_INSPECTIONS', 'HSE inspections', 'Monthly health, safety and environment checks at every station and site.', 560),
    ('PUPIL_LOANS', 'Laptops and books lent to pupils', 'Lend devices and textbooks to pupils for the term, and see who has what.', 570),
    ('TERM_RETURNS', 'End-of-term returns', 'Check everything back in at the end of term, with charges for anything lost or damaged.', 580),
    ('FUNDING_REPORT', 'Funding report', 'Show what PTA, donor and government money paid for, asset by asset.', 590),
    ('PROJECT_PLANT', 'Plant allocated to projects', 'Know which plant, tools and cabins are on which project and site.', 600),
    ('PLANT_HIRE', 'Plant hired in and out', 'Track plant you hire from others and plant you hire out, with rates and dates.', 610),
    ('PLANT_LOGS', 'Daily plant logs', 'Record hours worked, idle and broken down each day, and see utilisation.', 620),
    ('STATUTORY_INSPECTIONS', 'Statutory examinations', 'Lifting equipment and scaffolding examined on time, with the certificates.', 630),
    ('RACK_POSITIONS', 'Racks and positions', 'Know what is in each rack, at which U position, in every site and data centre.', 640),
    ('CUSTOMER_EQUIPMENT', 'Customer premises equipment', 'Track routers and devices at customers, and recover them when the contract ends.', 650),
    ('END_OF_LIFE', 'End of vendor support', 'See which equipment is reaching the end of vendor support before it becomes a risk.', 660),
    ('EQUIPMENT_REQUESTS', 'Equipment requests', 'Staff ask for a laptop, chair or phone; a manager approves, and it is issued from store or bought.', 670),
    ('INSURANCE', 'Insurance policies and claims', 'Record policies and the assets they cover, lodge claims for damage or loss and follow them to settlement.', 680),
    ('LEAVER_CLEARANCE', 'Leaver clearance', 'Before someone leaves, every asset they hold is returned, passed on or charged, then cleared with a certificate.', 690);

UPDATE sector_feature SET created_by = 'V93';

CREATE TABLE landing_text (
    key         text PRIMARY KEY CHECK (key ~ '^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$'),
    value       text NOT NULL CHECK (length(btrim(value)) BETWEEN 1 AND 400),
    version     bigint NOT NULL DEFAULT 0,
    created_at  timestamptz NOT NULL DEFAULT now(),
    created_by  text,
    updated_at  timestamptz,
    updated_by  text
);

INSERT INTO landing_text (key, value, created_by) VALUES
    ('sectors.eyebrow', 'Sectors', 'V93'),
    ('sectors.title', 'See what your sector gets before you subscribe', 'V93'),
    ('sectors.intro', 'Every sector you subscribe to arrives set up for the way that kind of organisation works: its own categories, '
        || 'the details it records and tools made for it. Pick yours to see what it brings.', 'V93');

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        -- read by the API; only the platform console changes it
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON sector_feature, landing_text FROM asset_app;
        GRANT SELECT ON sector_feature, landing_text TO asset_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_platform') THEN
        -- the codes and keys are fixed by migrations (a new feature or text comes with its wording), so the console
        -- changes the wording only
        GRANT SELECT, UPDATE ON sector_feature, landing_text TO asset_platform;
        GRANT SELECT ON sector TO asset_platform;
    END IF;
END
$$;
