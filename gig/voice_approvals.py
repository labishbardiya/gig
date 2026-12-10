"""Bind spoken decisions to exactly the approval shown before the utterance."""

import base64
import binascii
import hmac
import json
import re
import secrets
import time

APPROVE = re.compile(
    r'(?:(?:yes|okay|ok)[, ]+)?(?:please )?'
    r'(?:approve|confirm|go (?:for it|ahead)|do it|proceed)'
    r'(?: (?:it|(?:call|delivery|message|share|scan) [1-9][0-9]{0,17}))?(?: please)?', re.I,
)
DENY = re.compile(
    r'(?:please )?(?:deny|reject|do not approve|don.t approve)'
    r'(?: (?:it|(?:call|delivery|message|share|scan) [1-9][0-9]{0,17}))?(?: please)?', re.I,
)
REFERENCE = re.compile(r'\b(call|delivery|message|share|scan) ([1-9][0-9]{0,17})\b', re.I)


class VoiceApprovals:
    def __init__(self, library, calls, deliveries, contacts, jobs):
        self.library = library
        self.calls = calls
        self.deliveries = deliveries
        self.contacts = contacts
        self.jobs = jobs
        self.key = secrets.token_bytes(32)

    def pending(self, session):
        with self.library.connect() as db:
            calls = db.execute("SELECT id, recipient, phone, task, mode FROM calls WHERE status='draft' ORDER BY id")
            rows = [{'kind': 'call', 'id': row['id'],
                     'label': (f"{row['mode'].title()} call to {row['recipient']}"
                               + (f" ({row['phone']})" if row['mode'] == 'live' else '')
                               + f": {row['task']}")}
                    for row in calls]
            deliveries = db.execute("SELECT id, document_id, channel, recipient FROM deliveries WHERE state='pending' ORDER BY id")
            rows.extend({'kind': 'delivery', 'id': row['id'],
                         'label': (f"PDF {row['document_id']} to Google Drive" if row['channel'] == 'drive'
                                   else f"PDF {row['document_id']} via {row['channel']} to {row['recipient']}")}
                        for row in deliveries)
            messages = db.execute("SELECT id, name, body FROM telegram_messages WHERE state='pending' ORDER BY id")
            rows.extend({'kind': 'message', 'id': row['id'],
                         'label': f"Telegram message to {row['name']}: {row['body']}"} for row in messages)
            shares = db.execute("SELECT id, document_id, recipient FROM approvals WHERE state='pending' ORDER BY id")
            rows.extend({'kind': 'share', 'id': row['id'],
                         'label': f"Share PDF {row['document_id']} with {row['recipient']}"} for row in shares)
        plan = self.jobs.current(session)
        if plan and plan['state'] == 'pending':
            rows.append({'kind': 'scan', 'id': plan['document'],
                         'revision': plan['revision'], 'label': f"Upload {plan['title']} to Google Drive"})
        return rows

    @staticmethod
    def reference(item):
        return [item['kind'], item['id'], item.get('revision')]

    def review(self, session):
        items = self.pending(session)
        shown = items[:20]
        raw = json.dumps([session, int(time.time()) + 120, len(items),
                          [self.reference(item) for item in shown]], separators=(',', ':')).encode()
        encoded = base64.urlsafe_b64encode(raw).decode().rstrip('=')
        signature = hmac.digest(self.key, raw, 'sha256').hex()
        return {'items': shown, 'total': len(items), 'context': f'{encoded}.{signature}'}

    def verified(self, session, context):
        if not isinstance(context, str) or not 1 <= len(context) <= 4096:
            raise ValueError('Review the pending approvals before approving by voice.')
        try:
            encoded, signature = context.split('.', 1)
            raw = base64.b64decode(encoded + '=' * (-len(encoded) % 4), altchars=b'-_', validate=True)
            if not hmac.compare_digest(hmac.digest(self.key, raw, 'sha256').hex(), signature):
                raise ValueError
            owner, expires, total, references = json.loads(raw)
            if owner != session or expires < time.time():
                raise ValueError
        except (ValueError, TypeError, binascii.Error):
            raise ValueError('That approval review expired. Review the current requests and try again.') from None
        return total, references

    @staticmethod
    def parse(command):
        text = command.strip().rstrip('.!?।').strip()
        decision = 'approve' if APPROVE.fullmatch(text) else 'deny' if DENY.fullmatch(text) else None
        if not decision:
            return None
        target = REFERENCE.search(text)
        return decision, (target[1].casefold(), int(target[2])) if target else None

    def decide(self, session, context, decision, target=None):
        if decision not in ('approve', 'deny'):
            raise ValueError('Choose Approve or Deny.')
        total, references = self.verified(session, context)
        pending = self.pending(session)
        if target is None and (total > 1 or len(pending) > 1):
            raise ValueError('More than one request is pending. Say the action and number shown in Approvals, '
                             'for example “approve call 12”.')
        candidates = [item for item in pending if self.reference(item) in references and
                      (target is None or (item['kind'], item['id']) == target)]
        if len(candidates) != 1:
            raise ValueError('No matching reviewed request is pending. Review the latest approvals and try again.')
        row = candidates[0]
        identifier = row['id']
        if row['kind'] == 'call':
            self.calls.act({'id': identifier, 'action': decision})
        elif row['kind'] == 'delivery':
            self.deliveries.decide({'id': identifier, 'decision': decision})
        elif row['kind'] == 'message':
            self.contacts.decide({'id': identifier, 'decision': decision})
        elif row['kind'] == 'share':
            self.library.decide(identifier, 'approved' if decision == 'approve' else 'denied')
        else:
            self.jobs.decide(session, row['revision'], identifier, decision)
        answer = f"{'Approved' if decision == 'approve' else 'Denied'} {row['kind']} {identifier}."
        if decision == 'approve' and row['kind'] != 'share':
            answer += ' Check the status in Hey GIG.'
        return {'answer': answer, 'approval_decision': {'kind': row['kind'], 'id': identifier, 'decision': decision}}
