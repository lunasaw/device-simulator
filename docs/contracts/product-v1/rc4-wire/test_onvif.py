"""Correlate SOAP, WS-Discovery and RTSP examples without making a request."""
from datetime import datetime
from pathlib import Path
import unittest
from xml.etree import ElementTree as ET

HERE = Path(__file__).resolve().parent
OLD = HERE.parent / 'wire'
NS = dict(s='http://www.w3.org/2003/05/soap-envelope', a='http://www.w3.org/2005/08/addressing',
          d='http://www.onvif.org/ver10/device/wsdl', m='http://www.onvif.org/ver10/media/wsdl',
          tt='http://www.onvif.org/ver10/schema', p='http://www.onvif.org/ver20/ptz/wsdl',
          e='http://www.onvif.org/ver10/events/wsdl', n='http://docs.oasis-open.org/wsn/b-2')
BASE = 'http://127.0.0.1:9090/onvif/'
RTSP = 'rtsp://127.0.0.1:8554/D7/C1/main'
WSN = 'http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/'


def blocks(file):
    path = HERE / 'onvif' / file
    if not path.is_file():
        raise AssertionError(f'missing ONVIF examples: {file}')
    pairs = [entry.split('\n', 1) for entry in path.read_text().split('### ')[1:]]
    if len(dict(pairs)) != len(pairs):
        raise ValueError(file)
    return dict(pairs)


def soap(file):
    return {k: ET.fromstring(v) for k, v in blocks(file).items()}


def text(node, path):
    value = node.findtext(path, namespaces=NS)
    if not value:
        raise ValueError(path)
    return value


class Onvif(unittest.TestCase):
    def pair(self, messages, name, service, endpoint, action=None):
        req, res = messages[name], messages[name + 'Response']
        mid = text(req, 's:Header/a:MessageID')
        self.assertEqual(text(res, 's:Header/a:RelatesTo'), mid)
        self.assertEqual(text(req, 's:Header/a:To'), endpoint)
        for doc, suffix in ((req, ''), (res, 'Response')):
            self.assertEqual(doc.tag, '{' + NS['s'] + '}Envelope')
            body, = doc.find('s:Body', NS)
            self.assertEqual(body.tag, '{' + NS[service] + '}' + name + suffix)
            uri = action + (suffix or 'Request') if action else NS[service] + '/' + name + suffix
            self.assertEqual(text(doc, 's:Header/a:Action'), uri)
        return req, res

    def test_discovery_services_profile_and_uri_are_one_chain(self):
        m = soap('media.soap')
        match = ET.parse(OLD / 'onvif-probe-matches.xml')
        address = match.findtext('.//{*}XAddrs')
        self.assertEqual(address, BASE + 'device_service')
        _, services = self.pair(m, 'GetServices', 'd', address)
        endpoints = {text(s, 'd:Namespace'): text(s, 'd:XAddr') for s in services.findall('.//d:Service', NS)}
        self.assertEqual(endpoints, {NS[k]: BASE + v for k, v in
                                     [('d', 'device_service'), ('p', 'ptz'), ('m', 'media'), ('e', 'events')]})
        media = endpoints[NS['m']]
        _, profiles = self.pair(m, 'GetProfiles', 'm', media)
        ids = [el.get('token') for el in profiles.findall('.//m:Profiles', NS)]
        self.assertEqual(ids, ['D7-C1-sub', 'D7-C1-main'])
        req, stream = self.pair(m, 'GetStreamUri', 'm', media)
        self.assertEqual(text(req, './/m:ProfileToken'), ids[1])
        self.assertEqual(text(req, './/tt:Transport/tt:Protocol'), 'RTSP')
        self.assertEqual(text(stream, './/m:MediaUri/tt:Uri'), RTSP)

    def test_ptz_uses_same_profile_and_separate_readback(self):
        m = soap('media.soap')
        stop, _ = self.pair(m, 'Stop', 'p', BASE + 'ptz')
        status, result = self.pair(m, 'GetStatus', 'p', BASE + 'ptz')
        for req in (stop, status):
            self.assertEqual(text(req, './/p:ProfileToken'), text(m['GetStreamUri'], './/m:ProfileToken'))
        self.assertEqual(text(result, './/tt:MoveStatus/tt:PanTilt'), 'IDLE')
        self.assertEqual(result.find('.//tt:Position/tt:PanTilt', NS).get('x'), '0.25')

    def test_cross_device_token_fault_not_a_stream(self):
        m = soap('media.soap')
        req, fault = m['unknown'], m['fault']
        self.assertEqual(text(req, './/m:ProfileToken'), 'D8-C1-main')
        self.assertEqual(text(fault, 's:Header/a:RelatesTo'), text(req, 's:Header/a:MessageID'))
        self.assertEqual(text(fault, 's:Body/s:Fault/s:Code/s:Subcode/s:Subcode/s:Value'), 'ter:NoProfile')
        self.assertIsNone(fault.find('.//tt:Uri', NS))
        self.assertNotEqual(text(req, 's:Header/a:MessageID'), text(m['GetStreamUri'], 's:Header/a:MessageID'))

    def test_pullpoint_uses_subscription_address_and_new_expiry(self):
        m = soap('events.soap')
        _, created = self.pair(m, 'CreatePullPointSubscription', 'e', BASE + 'events',
                               NS['e'] + '/EventPortType/CreatePullPointSubscription')
        endpoint = text(created, './/e:SubscriptionReference/a:Address')
        self.assertEqual(endpoint, BASE + 'pull/7')
        _, pull = self.pair(m, 'PullMessages', 'e', endpoint, NS['e'] + '/PullPointSubscription/PullMessages')
        self.assertEqual(pull.find('.//tt:SimpleItem[@Name="IsMotion"]', NS).get('Value'), 'true')
        _, renewed = self.pair(m, 'Renew', 'n', endpoint, WSN + 'Renew')
        self.assertLess(datetime.fromisoformat(text(created, './/n:TerminationTime')),
                        datetime.fromisoformat(text(renewed, './/n:TerminationTime')))
        self.pair(m, 'Unsubscribe', 'n', endpoint, WSN + 'Unsubscribe')
        self.assertEqual(len({text(m[k], 's:Header/a:MessageID') for k in m if not k.endswith('Response')}), 4)

    def test_rtsp_tracks_cseq_transport_and_release_per_reader(self):
        m = blocks('readers.rtsp')
        def legacy(name):
            return (OLD / (name + '.rtsp')).read_text()
        def parts(raw):
            head, _, body = raw.partition('\n\n')
            line, *headers = head.splitlines()
            h = dict(x.split(': ', 1) for x in headers)
            self.assertEqual(int(h.get('Content-Length', '0')), len(body.replace('\n', '\r\n').encode()))
            return line, h, body
        def exchange(req, res, seq, verb, url=RTSP, code=200):
            first, a, _ = parts(req)
            status, b, data = parts(res)
            self.assertEqual(first, f'{verb} {url} RTSP/1.0')
            self.assertTrue(status.startswith(f'RTSP/1.0 {code} '))
            self.assertEqual((a['CSeq'], b['CSeq']), (str(seq), str(seq)))
            return a, b, data
        _, reply, sdp = exchange(m['describe'], m['sdp'], 1, 'DESCRIBE')
        track = reply['Content-Base'] + 'track1'
        self.assertIn('a=control:track1', sdp.splitlines())
        a, b, _ = exchange(legacy('rtsp-setup'), m['tcp-ok'], 2, 'SETUP', track)
        self.assertEqual(a['Transport'], b['Transport'])
        self.assertEqual(b['Session'], '81001')
        c, d, _ = exchange(m['udp'], m['udp-ok'], 2, 'SETUP', track)
        self.assertIn('client_port=16000-16001', c['Transport'])
        self.assertIn('server_port=17000-17001', d['Transport'])
        self.assertEqual(d['Session'], '81002')
        for req, res, seq, verb in [(legacy('play'), legacy('play-ok'), 3, 'PLAY'),
                                    (legacy('rtsp-teardown'), m['closed'], 4, 'TEARDOWN')]:
            x, y, _ = exchange(req, res, seq, verb)
            self.assertEqual((x['Session'], y['Session']), ('81001', '81001'))
        exchange(legacy('play'), legacy('play-failed'), 3, 'PLAY', code=454)

    def test_capabilities_do_not_authorize_cross_host_xaddr(self):
        m = soap('capabilities.soap')
        req, res = self.pair(m, 'GetCapabilities', 'd', BASE + 'device_service')
        self.assertEqual(text(req, './/d:Category'), 'Media')
        self.assertEqual(text(res, './/tt:StreamingCapabilities/tt:RTP_RTSP_TCP'), 'true')
        approved = {BASE + 'media'}
        self.assertIn(text(res, './/tt:Media/tt:XAddr'), approved)
        self.assertEqual(text(m['outside'], 's:Header/a:RelatesTo'), text(req, 's:Header/a:MessageID'))
        self.assertNotIn(text(m['outside'], './/tt:Media/tt:XAddr'), approved)
