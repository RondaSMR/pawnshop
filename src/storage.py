"""Хранение договоров и транзакционный выкуп на учебных данных."""

import argparse
from contextlib import closing
from datetime import date
from decimal import Decimal
from pathlib import Path
import sqlite3

from main import load_loans, quote, redeem, validate

ROOT = Path(__file__).resolve().parents[1]
CENT_SCALE = 100
RATIO_SCALE = 1_000_000


def connect(path):
    connection = sqlite3.connect(path)
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA foreign_keys = ON")
    return connection


def scaled(value, scale):
    units = Decimal(value) * scale
    if units != units.to_integral_value():
        raise ValueError("Значение превышает точность хранилища")
    return int(units)


def initialize(connection, path):
    connection.executescript((ROOT / "db/schema.sql").read_text(encoding="utf-8"))
    with connection:
        connection.execute("INSERT INTO employees VALUES ('E001', 'Учебный оператор', 'operator')")
        for source in load_loans(path):
            principal, rate, cap, issued, due, grace = validate(source)
            loan_id = source["id"]
            connection.execute("INSERT INTO clients VALUES (?, ?)", (loan_id, f"Клиент {loan_id}"))
            connection.execute(
                "INSERT INTO loans VALUES (?, ?, 'E001', ?, ?, ?, ?, ?, ?, ?, NULL)",
                (loan_id, loan_id, scaled(principal, CENT_SCALE), scaled(rate, RATIO_SCALE),
                 scaled(cap, RATIO_SCALE), issued.isoformat(), due.isoformat(),
                 grace.isoformat(), source["status"]),
            )
            item_status = {"open": "stored", "redeemed": "returned", "sold": "sold"}
            connection.execute(
                "INSERT INTO pledged_items VALUES (?, ?, ?, ?, ?, NULL, ?)",
                (loan_id, loan_id, f"Учебный предмет {loan_id}", scaled(principal, CENT_SCALE),
                 loan_id, item_status[source["status"]]),
            )


def get_loan(connection, loan_id):
    row = connection.execute("SELECT * FROM loans WHERE loan_id = ?", (loan_id,)).fetchone()
    if row is None:
        raise ValueError("Договор не найден")
    return dict(
        id=row["loan_id"], principal=Decimal(row["principal_kopecks"]) / CENT_SCALE,
        daily_rate=Decimal(row["daily_rate_ppm"]) / RATIO_SCALE,
        cap_ratio=Decimal(row["cap_ratio_ppm"]) / RATIO_SCALE,
        issued=row["issued"], due=row["due"], grace_until=row["grace_until"],
        status=row["status"],
    )


def expired(connection, on_date):
    rows = connection.execute(
        "SELECT loan_id FROM loans WHERE status = 'open' AND grace_until < ? ORDER BY loan_id",
        (on_date.isoformat(),),
    )
    return [row["loan_id"] for row in rows]


def save_redemption(connection, loan_id, amount, on_date, external_id, employee_id="E001"):
    if not external_id.strip() or not amount.is_finite() or amount <= 0:
        raise ValueError("Требуются номер платежа и положительная конечная сумма")
    cents = scaled(amount, CENT_SCALE)
    day = on_date.isoformat()
    connection.execute("BEGIN IMMEDIATE")
    with connection:
        previous = connection.execute(
            "SELECT * FROM operations WHERE external_id = ?", (external_id,)
        ).fetchone()
        if previous:
            if (previous["loan_id"], previous["amount_kopecks"],
                previous["operation_date"], previous["operation_kind"]
                ) != (loan_id, cents, day, "redemption"):
                raise ValueError("Внешний номер уже относится к другой операции")
            return previous["operation_id"]

        closed = redeem(get_loan(connection, loan_id), amount, on_date)
        updated = connection.execute(
            "UPDATE loans SET status = ?, closed_on = ? WHERE loan_id = ? AND status = 'open'",
            (closed["status"], day, loan_id),
        )
        if updated.rowcount != 1:
            raise ValueError("Договор уже закрыт")
        updated_items = connection.execute(
            "UPDATE pledged_items SET status = 'returned' WHERE loan_id = ? AND status = 'stored'",
            (loan_id,),
        )
        if updated_items.rowcount == 0:
            raise ValueError("Предмет залога на хранении отсутствует")
        result = connection.execute(
            """INSERT INTO operations
               (loan_id, employee_id, operation_kind, operation_date, amount_kopecks, external_id)
               VALUES (?, ?, 'redemption', ?, ?, ?)""",
            (loan_id, employee_id, day, cents, external_id),
        )
        return result.lastrowid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", type=Path)
    parser.add_argument("--init", action="store_true")
    parser.add_argument("--as-of", type=date.fromisoformat, default=date(2026, 10, 5))
    parser.add_argument("--redeem", nargs=3, metavar=("LOAN", "AMOUNT", "PAYMENT_ID"))
    args = parser.parse_args()
    try:
        with closing(connect(args.database)) as connection:
            if args.init:
                initialize(connection, ROOT / "data/loans.json")
            if args.redeem:
                loan, amount, external_id = args.redeem
                print("Номер операции:", save_redemption(
                    connection, loan, Decimal(amount), args.as_of, external_id
                ))
            else:
                print("Истёк льготный срок:", ", ".join(expired(connection, args.as_of)) or "нет")
                for row in connection.execute("SELECT loan_id FROM loans WHERE status = 'open'"):
                    loan_id = row["loan_id"]
                    print(loan_id, quote(get_loan(connection, loan_id), args.as_of))
    except (ValueError, ArithmeticError, sqlite3.Error) as error:
        parser.exit(2, f"Ошибка: {error}\n")


if __name__ == "__main__":
    main()
