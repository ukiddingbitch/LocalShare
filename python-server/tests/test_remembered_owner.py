"""Durable browser trust, bounded renewal, revocation and failure atomicity."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from localshare.owner import RememberedOwners, LIFETIME, RENEW_AFTER, MAX_BROWSERS


class RememberedOwnerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = Path(self.temp.name) / 'owner-browsers.json'
        self.now = 1000000
        self.auth = self.reload()

    def tearDown(self):
        self.temp.cleanup()

    def reload(self):
        return RememberedOwners(self.path, clock=lambda: self.now)

    def owner(self):
        return self.auth.bootstrap(self.auth.invite())

    def test_restart_retains_only_hash_and_stable_csrf(self):
        client = self.owner()
        saved = self.path.read_text()
        self.assertNotIn(client.secret, saved)
        self.assertIn(self.auth.digest(client.secret), saved)
        restored = self.reload().authenticate(client.secret)
        self.assertEqual(restored.csrf, client.csrf)
        self.assertEqual(restored.expires, client.expires)
        if os.name != 'nt':
            self.assertEqual(self.path.stat().st_mode & 0o777, 0o600)

    def test_consumed_and_expired_invites_do_not_remove_existing_trust(self):
        token = self.auth.invite()
        client = self.auth.bootstrap(token)
        self.assertIsNone(self.auth.bootstrap(token))
        other = self.auth.invite()
        self.auth.nonce_expires = 0
        self.assertIsNone(self.auth.bootstrap(other))
        self.auth.reset()
        self.assertIs(self.auth.authenticate(client.secret), client)

    def test_multiple_owner_browsers_are_independent(self):
        a, b = self.owner(), self.owner()
        self.auth.invalidate(a)
        self.assertIsNone(self.auth.authenticate(a.secret))
        restored = self.reload()
        self.assertIsNone(restored.authenticate(a.secret))
        self.assertIsNotNone(restored.authenticate(b.secret))

    def test_sliding_renewal_is_daily_and_survives_restart(self):
        client = self.owner()
        with mock.patch.object(self.auth, '_save', wraps=self.auth._save) as save:
            self.assertFalse(self.auth.renew(client))
            save.assert_not_called()
            self.now += RENEW_AFTER
            self.assertTrue(self.auth.renew(client))
            self.assertFalse(self.auth.renew(client))
            self.assertEqual(save.call_count, 1)
        self.assertEqual(self.reload().authenticate(client.secret).expires, self.now + LIFETIME)
        self.now += LIFETIME
        self.assertIsNone(self.auth.authenticate(client.secret))
        self.assertFalse(self.auth.renew(client))

    def test_missing_modified_malformed_credentials_never_authenticate(self):
        client = self.owner()
        for value in (None, '', 123, [], 'x' * 64, client.secret[:-1], '0' * 64):
            self.assertIsNone(self.auth.authenticate(value))

    def test_atomic_save_failure_keeps_previous_trust_and_invitation(self):
        client = self.owner()
        previous = self.path.read_bytes()
        token = self.auth.invite()
        with mock.patch('localshare.owner.os.replace', side_effect=OSError('Fixture failure')):
            with self.assertRaises(OSError):
                self.auth.bootstrap(token)
            with self.assertRaises(OSError):
                self.auth.invalidate(client)
        self.assertEqual(self.path.read_bytes(), previous)
        self.assertIs(self.auth.authenticate(client.secret), client)
        self.assertEqual(len(list(self.path.parent.glob('.owner-*.tmp'))), 0)
        self.assertIsNotNone(self.auth.bootstrap(token))

    def test_corrupt_oversized_and_invalid_trust_fail_closed(self):
        for value in (b'{', b' ' * 32769, b'{"version":2,"browsers":{}}',
                      b'{"version":1,"browsers":{"bad":{}}}'):
            self.path.write_bytes(value)
            with self.assertRaises(ValueError):
                self.reload()

    def test_symlink_trust_is_rejected(self):
        target = self.path.with_name('target.json')
        target.write_text(json.dumps({'version': 1, 'browsers': {}}))
        try:
            self.path.symlink_to(target)
        except OSError:
            self.skipTest('OS does not permit unprivileged symlinks')
        with self.assertRaises(OSError):
            self.reload()

    def test_browser_limit_does_not_evict_a_valid_owner(self):
        first = self.owner()
        for _ in range(MAX_BROWSERS - 1):
            self.owner()
        with self.assertRaises(ValueError):
            self.owner()
        self.assertIs(self.auth.authenticate(first.secret), first)
        self.now += LIFETIME
        self.assertIsNotNone(self.owner())


if __name__ == '__main__':
    unittest.main()
