PRAGMA foreign_keys = ON;

CREATE TABLE clients (
    client_id TEXT PRIMARY KEY NOT NULL,
    display_name TEXT NOT NULL
);

CREATE TABLE employees (
    employee_id TEXT PRIMARY KEY NOT NULL,
    display_name TEXT NOT NULL,
    role TEXT NOT NULL
);

CREATE TABLE loans (
    loan_id TEXT PRIMARY KEY NOT NULL,
    client_id TEXT NOT NULL REFERENCES clients(client_id),
    employee_id TEXT NOT NULL REFERENCES employees(employee_id),
    principal_kopecks INTEGER NOT NULL CHECK (principal_kopecks BETWEEN 1 AND 10000000000),
    daily_rate_ppm INTEGER NOT NULL CHECK (daily_rate_ppm BETWEEN 0 AND 10000),
    cap_ratio_ppm INTEGER NOT NULL CHECK (cap_ratio_ppm BETWEEN 0 AND 1000000),
    issued TEXT NOT NULL CHECK (date(issued, '+0 days') IS issued),
    due TEXT NOT NULL CHECK (date(due, '+0 days') IS due),
    grace_until TEXT NOT NULL CHECK (date(grace_until, '+0 days') IS grace_until),
    status TEXT NOT NULL CHECK (status IN ('open', 'redeemed', 'sold')),
    closed_on TEXT,
    CHECK (issued < due AND due < grace_until),
    CHECK (status <> 'open' OR closed_on IS NULL),
    CHECK (closed_on IS NULL OR (date(closed_on, '+0 days') IS closed_on AND closed_on >= issued))
) STRICT;

CREATE TABLE pledged_items (
    item_id TEXT PRIMARY KEY NOT NULL,
    loan_id TEXT NOT NULL REFERENCES loans(loan_id),
    description TEXT NOT NULL,
    appraisal_kopecks INTEGER NOT NULL CHECK (appraisal_kopecks > 0),
    storage_slot TEXT NOT NULL,
    insurance_reference TEXT,
    status TEXT NOT NULL CHECK (status IN ('stored', 'returned', 'sold'))
) STRICT;

CREATE TABLE operations (
    operation_id INTEGER PRIMARY KEY,
    loan_id TEXT NOT NULL REFERENCES loans(loan_id),
    employee_id TEXT NOT NULL REFERENCES employees(employee_id),
    operation_kind TEXT NOT NULL CHECK (operation_kind IN ('issue', 'redemption')),
    operation_date TEXT NOT NULL CHECK (date(operation_date, '+0 days') IS operation_date),
    amount_kopecks INTEGER NOT NULL CHECK (amount_kopecks > 0),
    external_id TEXT NOT NULL UNIQUE CHECK (length(trim(external_id)) > 0)
) STRICT;

CREATE INDEX loans_by_status_and_grace ON loans (status, grace_until);
CREATE INDEX items_by_loan ON pledged_items (loan_id);
CREATE INDEX operations_by_loan ON operations (loan_id);
CREATE UNIQUE INDEX one_redemption_per_loan
    ON operations (loan_id) WHERE operation_kind = 'redemption';
