"""Validate synthetic ZLM HTTP exchanges against the pinned API, offline."""
import json
from pathlib import Path
import unittest
from urllib.parse import parse_qsl

ZLM = Path(__file__).resolve().parent / 'zlm'
ACTIVE = 'i1-r1-s1-live3-g7'
BASE = dict(vhost='__defaultVhost__', app='rtp')
MODES = {'udp': (0, 'i1-r1-s1-live1-g7', 15000),
         'passive': (1, 'i1-r1-s1-live2-g7', 15004),
         'active': (2, ACTIVE, 15008)}


def unpack_http(message):
    head, body = message.split('\n\n', 1)
    start, *headers = head.splitlines()
    fields = dict(line.split(': ', 1) for line in headers)
    if len(fields) != len(headers) or int(fields['Content-Length']) != len(body.encode()):
        raise ValueError(start)
    return start, fields, body


def exchanges(filename):
    path = ZLM / filename
    if not path.is_file():
        raise AssertionError(f'missing native ZLM examples: {filename}')
    cases = {}
    for block in path.read_text().split('### ')[1:]:
        key, pair = block.rstrip('\n').split('\n', 1)
        request, response = pair.split('\nHTTP/1.1 ')
        start, headers, raw = unpack_http(request)
        status, reply, data = unpack_http('HTTP/1.1 ' + response)
        if (key in cases or headers['Host'] != '127.0.0.1:8080' or
                status != 'HTTP/1.1 200 OK' or reply['Content-Type'] != 'application/json'):
            raise ValueError(key)
        if headers['Content-Type'] == 'application/x-www-form-urlencoded':
            args = parse_qsl(raw, strict_parsing=True, keep_blank_values=True)
            payload = dict(args)
            if len(payload) != len(args) or payload.pop('secret') != 'REDACTED':
                raise ValueError(key)
        elif headers['Content-Type'] == 'application/json':
            payload = json.loads(raw)
        else:
            raise ValueError(key)
        result = json.loads(data)
        if type(result['code']) is not int:
            raise ValueError(key)
        cases[key] = start, payload, result
    return cases


def destination(offer, answer, allowed):
    """Only for these single-video example SDPs. Return the permitted active target."""
    if ('a=setup:active' not in offer or 'a=setup:passive' not in answer or
            'a=setup:active' in answer or 'a=connection:new' not in answer or
            'a=sendonly' not in answer or 'a=rtpmap:96 PS/90000' not in answer or
            'y=0100000001' not in answer):
        return None
    c, = [x for x in answer if x.startswith('c=')]
    m, = [x for x in answer if x.startswith('m=')]
    media, port, proto, pt = m.split()
    addr = c.removeprefix('c=IN IP4 ')
    if (media, proto, pt) != ('m=video', 'TCP/RTP/AVP', '96') or not 0 < int(port) <= 65535:
        return None
    return (addr, port) if (addr, int(port)) in allowed else None


class Zlm(unittest.TestCase):
    def test_open_and_close_one_tuple_per_direction(self):
        http = exchanges('control.http')
        for mode, (number, stream, port) in MODES.items():
            with self.subTest(mode=mode):
                op, args, reply = http['open-' + mode]
                self.assertEqual(op, 'POST /index/api/openRtpServer HTTP/1.1')
                self.assertEqual(args, dict(BASE, stream_id=stream, port='0', tcp_mode=str(number),
                                            local_ip='127.0.0.1', ssrc='100000001'))
                self.assertEqual(reply, dict(code=0, port=port))
                close, params, result = http['close-' + mode]
                self.assertEqual(close, 'POST /index/api/closeRtpServer HTTP/1.1')
                self.assertEqual(params, dict(BASE, stream_id=stream))
                self.assertEqual(result, dict(code=0, hit=1))
                self.assertIs(type(result['hit']), int)
                offer = (ZLM / f'{mode}-offer.sdp').read_text().splitlines()
                answer = (ZLM / f'{mode}-answer.sdp').read_text().splitlines()
                transport = 'TCP/RTP/AVP' if number else 'RTP/AVP'
                self.assertIn(f'm=video {port} {transport} 96', offer)
                self.assertIn('c=IN IP4 127.0.0.1', offer)
                self.assertIn('a=recvonly', offer)
                self.assertIn('a=sendonly', answer)
                for sdp, setup in ((offer, mode), (answer, 'active' if number == 1 else 'passive')):
                    self.assertIn('a=rtpmap:96 PS/90000', sdp)
                    self.assertIn('y=0100000001', sdp)
                    self.assertEqual([a for a in sdp if a.startswith('a=setup:')],
                                     [f'a=setup:{setup}'] if number else [])
                    self.assertEqual('a=connection:new' in sdp, bool(number))
                    self.assertRegex(next(x for x in sdp if x.startswith('m=')),
                                     rf'^m=video [1-9]\d* {transport} 96$')

    def test_connect_only_to_reauthorized_passive_answer(self):
        http = exchanges('control.http')
        connect, args, result = http['connect-active']
        self.assertEqual(connect, 'POST /index/api/connectRtpServer HTTP/1.1')
        self.assertEqual(result, dict(code=0))
        allowed = {('127.0.0.2', 25008)}
        for mode in MODES:
            offer = (ZLM / f'{mode}-offer.sdp').read_text().splitlines()
            answer = (ZLM / f'{mode}-answer.sdp').read_text().splitlines()
            target = destination(offer, answer, allowed)
            if mode != 'active':
                self.assertIsNone(target)
                continue
            self.assertEqual(target, ('127.0.0.2', '25008'))
            self.assertEqual(args, dict(BASE, stream_id=ACTIVE, dst_url=target[0], dst_port=target[1]))
            self.assertIsNone(destination(offer, answer, set()))
            for name in ('conflict', 'denied'):
                bad = (ZLM / f'{name}-answer.sdp').read_text().splitlines()
                self.assertIsNone(destination(offer, bad, allowed))
            for old, new in [('25008', '0'), ('96', '97'), ('0100000001', '0100000002')]:
                self.assertIsNone(destination(offer, [x.replace(old, new) for x in answer], allowed))

    def test_http_success_can_carry_error_or_close_miss(self):
        http = exchanges('control.http')
        for case, original, code in [('duplicate', 'open-active', -300), ('failed', 'connect-active', -1),
                                     ('forbidden', 'close-active', -100), ('miss', 'close-active', 0),
                                     ('miss-passive', 'close-passive', 0)]:
            self.assertEqual(http[case][:2], http[original][:2])
            reply = http[case][2]
            self.assertEqual(reply['code'], code)
            if code:
                self.assertTrue(reply['msg'])
                self.assertFalse({'hit', 'port'} & reply.keys())
            else:
                self.assertIs(type(reply['hit']), int)
                self.assertEqual(reply['hit'], 0)

    def test_polling_evidence_is_top_level_and_not_decoder_output(self):
        http = exchanges('evidence.http')
        for case, api, args, status in [
                ('rtp', 'getRtpInfo', dict(BASE, stream_id=ACTIVE), 0),
                ('no-process', 'getRtpInfo', dict(BASE, stream_id=ACTIVE), 0),
                ('tracks', 'getMediaInfo', dict(BASE, stream=ACTIVE, schema='rtsp'), 0),
                ('no-media', 'getMediaInfo', dict(BASE, stream=ACTIVE, schema='rtsp'), -500),
                ('ports', 'listRtpServer', {}, 0)]:
            op, params, reply = http[case]
            self.assertEqual(op, f'POST /index/api/{api} HTTP/1.1')
            self.assertEqual(params, args)
            self.assertEqual(reply['code'], status)
        self.assertEqual(http['no-process'][2], {'code': 0, 'exist': False})
        rtp = http['rtp'][2]
        self.assertIs(rtp['exist'], True)
        self.assertEqual((rtp['peer_ip'], rtp['peer_port'], rtp['local_port']), ('127.0.0.2', 25008, 15008))
        self.assertEqual(set(rtp), {'code', 'exist', 'identifier', 'local_ip', 'local_port', 'peer_ip', 'peer_port'})
        media = http['tracks'][2]
        self.assertEqual(media['stream'], ACTIVE)
        self.assertEqual(media['originSock'], {k: v for k, v in rtp.items() if k not in ('exist', 'code')})
        track, = media['tracks']
        self.assertEqual((track['codec_id_name'], track['ready'], track['frames']), ('H264', True, 18))
        self.assertFalse({'decodedFrames', 'firstPacketTime', 'presented'} & (media.keys() | track.keys()))
        item, = http['ports'][2]['data']
        self.assertEqual(item, dict(BASE, stream_id=ACTIVE, port=15008, ssrc=100000001, tcp_mode=2, only_track=0))

    def test_hooks_use_different_stream_keys_and_isolate_old_generation(self):
        http = exchanges('evidence.http')
        for case, event in [('up', 'stream_changed'), ('down-old', 'stream_changed'), ('timeout', 'rtp_server_timeout')]:
            start, payload, ack = http[case]
            self.assertEqual(start, f'POST /hook/on_{event} HTTP/1.1')
            self.assertEqual(payload['mediaServerId'], 'node1')
            self.assertIs(type(payload['hook_index']), int)
            self.assertEqual(ack, dict(code=0))
            for k, v in BASE.items():
                self.assertEqual(payload[k], v)
        up, old, timeout = (http[k][1] for k in ('up', 'down-old', 'timeout'))
        self.assertIs(up['regist'], True)
        self.assertEqual(up['stream'], ACTIVE)
        self.assertIs(old['regist'], False)
        self.assertEqual(old['stream'], 'i1-r1-s1-live3-g6')
        self.assertNotIn('tracks', old)
        self.assertEqual((timeout['stream_id'], timeout['local_port'], timeout['tcp_mode']),
                         ('i1-r1-s1-live2-g7', 15004, 1))
        self.assertNotIn('stream', timeout)
