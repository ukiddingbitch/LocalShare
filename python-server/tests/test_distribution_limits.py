"""Admission checks use logical sizes only; no multi-GiB file is created."""
from pathlib import Path
import tempfile
import unittest

from localshare.store import Store, MAX_FILE, DEFAULT_QUOTA, DEFAULT_CLIENT_QUOTA


class DistributionQuotaTests(unittest.TestCase):
    def make_store(self, **kwargs):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        store = Store(Path(directory.name) / "shared", **kwargs)
        self.addCleanup(store.close)
        return store

    def test_default_limits_accept_exact_25_gib_and_reject_one_more_byte(self):
        self.assertEqual(MAX_FILE, 25 * 1024**3)
        self.assertEqual(DEFAULT_QUOTA, 100 * 1024**3)
        self.assertEqual(DEFAULT_CLIENT_QUOTA, 25 * 1024**3)
        store = self.make_store(free=lambda: 1024**4)
        self.assertEqual(store.quota, DEFAULT_QUOTA)
        self.assertEqual(store.client_quota, DEFAULT_CLIENT_QUOTA)
        transfer, reservation = store.begin("client-a", "logical.bin", "application/octet-stream", MAX_FILE)
        self.assertEqual(reservation["remaining"], MAX_FILE)
        with self.assertRaisesRegex(ValueError, "Client quota"):
            store.begin("client-a", "one-more.bin", "application/octet-stream", 1)
        with self.assertRaisesRegex(ValueError, "Invalid size"):
            store.begin("client-b", "too-large.bin", "application/octet-stream", MAX_FILE + 1)
        self.assertFalse(list(store.directory.glob("*.bin")))
        self.assertFalse(list(store.directory.glob("*.part")))
        store.abort(transfer)

    def test_fifth_distinct_full_size_reservation_exceeds_100_gib_workspace(self):
        store = self.make_store(free=lambda: 1024**4)
        for index in range(4):
            store.begin(f"client-{index}", "logical.bin", "application/octet-stream", MAX_FILE)
        with self.assertRaisesRegex(ValueError, "Workspace quota"):
            store.begin("client-4", "logical.bin", "application/octet-stream", 1)
        self.assertEqual(len(store.reservations), 4)
        self.assertFalse(list(store.directory.glob("*.part")))

    def test_higher_quota_does_not_bypass_disk_headroom(self):
        reserve = 256 * 1024**2
        store = self.make_store(free=lambda: MAX_FILE + reserve + 4 * 1024**2 - 1)
        with self.assertRaisesRegex(ValueError, "Not enough storage"):
            store.begin("client-a", "logical.bin", "application/octet-stream", MAX_FILE)
        self.assertFalse(store.reservations)
        self.assertFalse(list(store.directory.glob("*.part")))


if __name__ == "__main__":
    unittest.main()
