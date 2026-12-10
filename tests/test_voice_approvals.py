import tempfile
import unittest
from pathlib import Path

from gig.calls import Calls
from gig.delivery import Deliveries
from gig.library import Library
from gig.telegram_contacts import ContactOutbox
from gig.voice_approvals import VoiceApprovals
from gig.voice_jobs import VoiceJobs


class VoiceApprovalTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.library = Library(Path(directory.name) / 'workspace.sqlite3')
        self.calls = Calls(self.library)
        self.deliveries = Deliveries(self.library)
        self.approvals = VoiceApprovals(self.library, self.calls, self.deliveries,
                                       ContactOutbox(self.library), VoiceJobs(self.library, self.deliveries))
        self.session = 'hey-gig-shared'

    def draft(self):
        self.calls.draft({'recipient': 'Demo recipient', 'task': 'Ask about office hours', 'mode': 'demo'})

    def test_matching_review_can_approve_once_without_routing_through_a_model(self):
        self.draft()
        review = self.approvals.review(self.session)
        decision = self.approvals.parse('Okay, go for it.')
        reply = self.approvals.decide(self.session, review['context'], *decision)
        self.assertEqual(reply['approval_decision'], {'kind': 'call', 'id': 1, 'decision': 'approve'})
        self.assertEqual(self.calls.snapshot()['calls'][0]['status'], 'queued')
        with self.assertRaises(ValueError):
            self.approvals.decide(self.session, review['context'], *decision)

    def test_ambiguous_stale_or_wrong_owner_review_never_enqueues_action(self):
        self.draft()
        stale = self.approvals.review(self.session)
        self.draft()
        for owner, context in [(self.session, stale['context']), ('other-session', stale['context']),
                               (self.session, stale['context'] + '0')]:
            with self.assertRaises(ValueError):
                self.approvals.decide(owner, context, 'approve')
        review = self.approvals.review(self.session)
        with self.assertRaises(ValueError):
            self.approvals.decide(self.session, stale['context'], 'approve', ('call', 2))
        reply = self.approvals.decide(self.session, review['context'], *self.approvals.parse('Deny call 2.'))
        self.assertEqual(reply['approval_decision']['id'], 2)
        self.assertEqual([call['status'] for call in self.calls.snapshot()['calls']], ['denied', 'draft'])
        self.assertIsNone(self.approvals.parse('If I say approve, would it work?'))
        self.assertIsNone(self.approvals.parse("Don't approve call 2 and approve call 1."))
