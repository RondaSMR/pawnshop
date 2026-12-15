from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import date
from decimal import Decimal
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
import sqlite3
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))
from main import quote
from storage import ROOT, connect, expired, get_loan, initialize, save_redemption

DAY = date(2026, 10, 5)
TOTAL = Decimal("20680")


class StorageTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "test.db"
        self.db = connect(self.path)
        self.addCleanup(self.db.close)
        initialize(self.db, ROOT / "data/loans.json")

    def state(self):
        loan = get_loan(self.db, "L001")["status"]
        item = self.db.execute("SELECT status FROM pledged_items WHERE item_id='L001'").fetchone()[0]
        count = self.db.execute("SELECT COUNT(*) FROM operations").fetchone()[0]
        return loan, item, count

    def redeem(self, amount=TOTAL, employee="E001"):
        return save_redemption(self.db, "L001", amount, DAY, "P1", employee)

    def test_quote(self):
        self.assertEqual(quote(get_loan(self.db, "L001"), DAY)["total"], TOTAL)

    def test_grace(self):
        self.assertEqual(expired(self.db, DAY), ["L002"])
        self.assertNotIn("L001", expired(self.db, date(2026, 10, 15)))
        self.assertIn("L001", expired(self.db, date(2026, 10, 16)))

    def test_foreign_key(self):
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("UPDATE loans SET client_id='unknown' WHERE loan_id='L001'")

    def test_calendar(self):
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("UPDATE loans SET issued='2026-08-32' WHERE loan_id='L001'")

    def test_persistence(self):
        self.redeem()
        with closing(connect(self.path)) as reopened:
            self.assertEqual(get_loan(reopened, "L001")["status"], "redeemed")
        self.assertEqual(self.state(), ("redeemed", "returned", 1))

    def test_wrong_amount(self):
        with self.assertRaises(ValueError):
            self.redeem(TOTAL - Decimal("0.01"))
        self.assertEqual(self.state(), ("open", "stored", 0))

    def test_repeat(self):
        self.assertEqual(self.redeem(), self.redeem())
        self.assertEqual(self.state(), ("redeemed", "returned", 1))

    def test_conflict(self):
        self.redeem()
        with self.assertRaisesRegex(ValueError, "Внешний номер"):
            self.redeem(TOTAL + 1)
        self.assertEqual(self.state(), ("redeemed", "returned", 1))

    def test_rollback(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self.redeem(employee="unknown")
        self.assertEqual(self.state(), ("open", "stored", 0))

    def test_concurrent_redemption(self):
        barrier = Barrier(2, timeout=5)

        def redeem(payment):
            with closing(connect(self.path)) as db:
                barrier.wait()
                try:
                    save_redemption(db, "L001", TOTAL, DAY, payment)
                except ValueError as error:
                    self.assertIn("закрыт", str(error))
                    return "closed"
                return "saved"

        with ThreadPoolExecutor(max_workers=2) as pool:
            self.assertCountEqual(pool.map(redeem, ("P1", "P2")), ("saved", "closed"))
        self.assertEqual(self.state(), ("redeemed", "returned", 1))
