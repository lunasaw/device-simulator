"""SIP transcript invariants. LF files are encoded to bytes before counting."""
from pathlib import Path
import re
import unittest
from xml.etree import ElementTree as ET

HERE = Path(__file__).resolve().parent
UPPER = '34020000002000000001'
DEVICE = '34020000001320000007'
CHANNEL = '34020000001310000007'


def packet(raw):
    head, _, body = raw.partition('\n\n')
    line, *headers = head.splitlines()
    h = dict(x.split(': ', 1) for x in headers)
    if len(h) != len(headers) or 'Authorization' in h:
        raise ValueError(line)
    encoding = re.search('encoding="([^"]+)"', body)
    data = body.replace('\n', '\r\n').encode(encoding[1] if encoding else 'ascii')
    if len(data) != int(h['Content-Length']):
        raise ValueError(f'bad body length: {line}')
    frame = head.replace('\n', '\r\n').encode('ascii') + b'\r\n\r\n' + data
    return line, h, body, frame


def transcript(name):
    p = HERE / 'sip' / (name + '.sip')
    if not p.is_file():
        raise AssertionError(f'missing SIP trace: {name}')
    records = {}
    for item in p.read_text().split('### ')[1:]:
        key, raw = item.split('\n', 1)
        if key in records:
            raise ValueError(key)
        records[key] = packet(raw)
    return records


def legacy(name):
    return packet((HERE.parent / 'wire' / (name + '.sip')).read_text())


def catalog(query, batches):
    """Explicit empty, partial, duplicates and unrelated responses have distinct outcomes."""
    q = ET.fromstring(query[2])
    codes = set()
    total = None
    for msg in batches:
        r = ET.fromstring(msg[2])
        if r.tag != 'Response' or any(q.findtext(k) != r.findtext(k) for k in ('CmdType', 'DeviceID', 'SN')):
            continue
        page = r.find('DeviceList')
        count = int(r.findtext('SumNum'))
        if len(page) != int(page.get('Num')) or total not in (None, count):
            raise ValueError('bad batch')
        total = count
        codes.update(i.findtext('DeviceID') for i in page)
    return codes, total == len(codes)


class Sip(unittest.TestCase):
    def transaction(self, req, reply, status):
        self.assertTrue(reply[0].startswith(f'SIP/2.0 {status} '))
        for key in ('Via', 'From', 'Call-ID', 'CSeq'):
            self.assertEqual(req[1][key], reply[1][key])
        self.assertEqual(req[0].split()[0], req[1]['CSeq'].split()[1])
        self.assertEqual(req[1]['To'].split(';tag=')[0], reply[1]['To'].split(';tag=')[0])

    def test_registration_alternatives_do_not_share_transactions(self):
        m = transcript('registration')
        for req, res, status in [('initial', 'challenge', 401), ('retry', 'accepted', 200),
                                 ('retry', 'busy', 486), ('retry', 'denied', 403),
                                 ('initial', 'none', 200), ('refresh', 'renewed', 200),
                                 ('logout', 'gone', 200)]:
            self.transaction(m[req], m[res], status)
        reg = [m[k][1] for k in ('initial', 'retry', 'refresh', 'logout')]
        self.assertEqual(len({h['Call-ID'] for h in reg}), 1)
        self.assertEqual(len({h['Via'] for h in reg}), 4)
        self.assertEqual([h['CSeq'] for h in reg], [f'{i} REGISTER' for i in range(1, 5)])
        for h in reg:
            self.assertIn(DEVICE, h['Contact'])
            self.assertIn(';transport=tcp', h['Contact'])
            self.assertTrue(h['Via'].startswith('SIP/2.0/TCP '))
        self.assertEqual([m[k][1]['Expires'] for k in ('accepted', 'none', 'renewed', 'logout', 'gone')],
                         ['3600', '3600', '3600', '0', '0'])
        self.assertEqual({h['X-GB-Ver'] for _, h, _, _ in m.values()}, {'3.0'})

    def test_tcp_framing_uses_wire_bytes_not_unicode_or_read_boundaries(self):
        m = transcript('messages')
        for key in ('heartbeat', 'query', 'page1', 'page2'):
            self.transaction(m[key], m[key + '-ok'], 200)
            self.assertIn('SIP/2.0/TCP ', m[key][1]['Via'])
        self.assertEqual(ET.fromstring(m['heartbeat'][2]).findtext('CmdType'), 'Keepalive')
        self.assertIn('𠀀'.encode('gb18030'), m['page1'][3])
        frames = [m[k][3] for k in ('heartbeat', 'page1', 'page2')]
        raw = b''.join(frames)
        cut = raw.index('𠀀'.encode('gb18030')) + 1
        buf, decoded = b'', []
        for chunk in (raw[:12], raw[12:cut], raw[cut:-1], raw[-1:]):
            buf += chunk
            while b'\r\n\r\n' in buf:
                head, data = buf.split(b'\r\n\r\n', 1)
                length = int(re.search(rb'Content-Length: (\d+)', head)[1])
                if len(data) < length:
                    break
                decoded.append(head + b'\r\n\r\n' + data[:length])
                buf = data[length:]
        self.assertEqual((decoded, buf), (frames, b''))

    def test_catalog_business_message_is_not_the_200(self):
        m = transcript('messages')
        q, a, b = (m[k] for k in ('query', 'page1', 'page2'))
        self.assertIn(DEVICE, q[0])
        self.assertTrue(all(UPPER in p[0] and DEVICE in p[1]['From'] for p in (a, b)))
        self.assertEqual(len({p[1]['Call-ID'] for p in (q, a, b)}), 3)
        self.assertEqual(catalog(q, []), (set(), False))
        self.assertEqual(catalog(q, [a, a, legacy('catalog-response')]), ({CHANNEL}, False))
        self.assertEqual(catalog(q, [b, a, b]), ({CHANNEL, '34020000001310000008'}, True))
        self.assertEqual(catalog(q, [m['empty']]), (set(), True))

    def test_early_cancel_ends_only_pending_invite(self):
        inv = legacy('01-invite')
        m = transcript('cancel')
        self.transaction(inv, m['trying'], 100)
        self.transaction(m['cancel'], m['cancel-ok'], 200)
        self.transaction(inv, m['terminated'], 487)
        for key in ('Via', 'From', 'Call-ID'):
            self.assertEqual({msg[1][key] for msg in (inv, m['cancel'], m['ack'])}, {inv[1][key]})
        self.assertEqual(m['cancel'][1]['To'], inv[1]['To'])
        self.assertEqual(m['ack'][1]['To'], m['terminated'][1]['To'])
        self.assertEqual(m['ack'][1]['CSeq'], '1 ACK')
        self.assertEqual(m['cancel'][1]['CSeq'], '1 CANCEL')

    def test_sip_tcp_can_offer_udp_and_reuse_established_tags(self):
        m = transcript('live')
        self.transaction(m['invite'], m['answer'], 200)
        self.transaction(m['bye'], m['released'], 200)
        self.assertIn(CHANNEL, m['invite'][0])
        self.assertEqual({p[1]['Call-ID'] for p in m.values()}, {'live-tcp-1@127.0.0.1'})
        self.assertEqual({p[1]['To'] for k, p in m.items() if k != 'invite'}, {m['answer'][1]['To']})
        self.assertEqual(len({p[1]['From'] for p in m.values()}), 1)
        for _, h, _, _ in m.values():
            self.assertTrue(h['Via'].startswith('SIP/2.0/TCP '))
        self.assertEqual([m[k][1]['CSeq'] for k in ('invite', 'ack', 'bye')], ['1 INVITE', '1 ACK', '2 BYE'])
        self.assertNotEqual(m['ack'][1]['Via'], m['invite'][1]['Via'])
        for k in ('invite', 'answer'):
            self.assertIn(' RTP/AVP 96', m[k][2])
            self.assertNotIn('a=setup:', m[k][2])

    def test_lower_routes_ptz_and_alarm_by_binding_not_source_port(self):
        m = transcript('lower')
        self.transaction(m['denied'], m['forbidden'], 403)
        for k in ('a', 'b'):
            self.transaction(m['ptz-' + k], m['ok-' + k], 200)
            ctrl, alarm = m['ptz-' + k], m['alarm-' + k]
            code = ET.fromstring(ctrl[2]).findtext('DeviceID')
            self.assertIn(code, ctrl[0])
            self.assertEqual(code, ET.fromstring(alarm[2]).findtext('DeviceID'))
            self.assertEqual(ET.fromstring(alarm[2]).findtext('CmdType'), 'Alarm')
            self.assertIn(ctrl[1]['From'].split('<sip:')[1].split('@')[0], alarm[0])
        self.assertIn('34020000001310000003', m['denied'][0])
        a, b = (m[k] for k in ('ptz-a', 'ptz-b'))
        self.assertNotEqual(a[1]['From'], b[1]['From'])
        self.assertTrue(all(':5060;' in p[1]['Via'] for p in (a, b)))
        self.assertIn('34020000001310000102', a[0])
        self.assertIn('34020000001310000202', b[0])

    def test_tcp_request_uri_never_requests_default_transport(self):
        for trace in ('registration', 'messages', 'live'):
            for start, headers, _, _ in transcript(trace).values():
                if not start.startswith('SIP/'):
                    with self.subTest(request=start):
                        self.assertTrue(start.split()[1].endswith(';transport=tcp'))
                        self.assertIn('SIP/2.0/TCP ', headers['Via'])
