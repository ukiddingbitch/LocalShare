"""One-use host handoff expires without invalidating an established session."""
import unittest
from localshare.auth import ControlAuth

class InvitationTests(unittest.TestCase):
    def test_expired_invitation_cannot_authenticate_and_renewed_one_is_single_use(self):
        now=[0.0];auth=ControlAuth(nonce_clock=lambda:now[0]);old=auth.nonce
        now[0]=300;self.assertIsNone(auth.bootstrap(old))
        token=auth.invite();client=auth.bootstrap(token)
        self.assertIsNotNone(client);self.assertIsNone(auth.bootstrap(token))
        next_token=auth.invite();now[0]+=300
        self.assertIsNone(auth.bootstrap(next_token))
        self.assertIs(auth.authenticate(client.secret),client)

if __name__=='__main__':unittest.main()
