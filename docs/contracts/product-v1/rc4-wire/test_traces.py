"""Check allowable evidence and ordering in the review vectors, not DS2 runtime."""
from pathlib import Path
import unittest

from test_zlm import exchanges

HERE = Path(__file__).resolve().parent


def vectors():
    p = HERE / 'traces.tsv'
    if not p.is_file():
        raise AssertionError('missing media and cleanup traces')
    traces = {}
    for row in p.read_text().splitlines()[1:]:
        name, steps = row.split('\t')
        if name in traces:
            raise ValueError(name)
        traces[name] = steps.split()
    return traces


def in_order(trace, *steps):
    it = iter(trace)
    return all(step in it for step in steps)


class Traces(unittest.TestCase):
    def test_active_is_distinct_from_passive_and_udp(self):
        cases = vectors()
        api = exchanges('control.http')
        for mode in ('udp', 'passive', 'active'):
            steps = cases[mode]
            self.assertTrue(in_order(steps, 'open-' + mode, 'INVITE', mode + '-answer', 'ACK',
                                     'RTP', 'BYE', 'close-' + mode, 'FREE'))
            calls = [api[key][0] for key in steps if key in api]
            self.assertEqual(calls.count('POST /index/api/connectRtpServer HTTP/1.1'), int(mode == 'active'))
            if mode == 'active':
                self.assertTrue(in_order(steps, 'active-answer', 'ALLOW', 'connect-active', 'RTP'))
            if mode == 'passive':
                self.assertTrue(in_order(steps, 'ACCEPT', 'RTP'))

    def test_failures_release_only_owned_resources(self):
        cases = vectors()
        self.assertEqual(cases['duplicate'], ['duplicate', 'REJECT'])
        self.assertEqual(cases['offline'], ['UNREACHABLE'])
        for name, trigger in [('conflict', 'conflict-answer'), ('denied', 'denied-answer'),
                              ('connect-fail', 'failed'), ('connect-timeout', 'CONNECT_TIMEOUT')]:
            steps = cases[name]
            self.assertTrue(in_order(steps, 'open-active', 'INVITE', 'ACK', 'BYE', 'close-active', 'FREE'))
            self.assertIn(trigger, steps)
            if name.startswith('connect-'):
                self.assertTrue(in_order(steps, 'active-answer', 'ALLOW', trigger, 'BYE'))
            else:
                self.assertTrue(in_order(steps, trigger, 'ACK'))
                self.assertTrue(set(steps).isdisjoint({'ALLOW', 'connect-active', 'failed', 'CONNECT_TIMEOUT'}))
            self.assertTrue(set(steps).isdisjoint({'RTP', 'FRAME', 'PRESENT'}))
        passive = cases['no-connect']
        self.assertTrue(in_order(passive, 'open-passive', 'ACK', 'timeout', 'BYE', 'miss-passive', 'ports', 'FREE'))
        self.assertTrue(set(passive).isdisjoint({'connect-active', 'ACCEPT', 'RTP'}))
        retry = cases['retry-close']
        self.assertTrue(in_order(retry, 'BYE', 'forbidden', 'REMAINING', 'close-active', 'FREE', 'STOP_AGAIN'))
        self.assertEqual((retry.count('BYE'), retry.count('open-active'), retry.count('close-active')), (1, 1, 1))

    def test_sender_receiver_demux_decode_and_present_have_distinct_witnesses(self):
        cases = vectors()
        for name in ('active', 'passive', 'udp', 'tracks-only', 'damaged', 'decoder', 'present',
                     'external-controller', 'no-packet', 'signal-only'):
            steps = cases[name]
            with self.subTest(case=name):
                self.assertIn('ACK', steps)
                if 'TX' in steps:
                    self.assertTrue(in_order(steps, 'ACK', 'TX', 'BYE'))
                if 'RTP' in steps:
                    self.assertTrue(in_order(steps, 'ACK', 'RTP', 'BYE'))
                if 'DEMUX' in steps:
                    self.assertTrue(in_order(steps, 'RTP', 'DEMUX'))
                if 'FRAME' in steps:
                    self.assertTrue(in_order(steps, 'DEMUX', 'FRAME'))
                if 'PRESENT' in steps:
                    self.assertTrue(in_order(steps, 'FRAME', 'PRESENT'))
        self.assertEqual(cases['signal-only'], ['INVITE', '200', 'ACK', 'SKIPPED', 'BYE'])
        self.assertTrue(in_order(cases['external-controller'], 'TX', 'UNAVAILABLE'))
        self.assertNotIn('RTP', cases['external-controller'])
        self.assertTrue(in_order(cases['no-packet'], 'WINDOW_ZERO', 'LATE_RTP'))
        self.assertNotIn('RTP', cases['no-packet'])
        self.assertTrue(in_order(cases['tracks-only'], 'rtp', 'up', 'tracks', 'down-old', 'BYE'))
        self.assertTrue(set(cases['tracks-only']).isdisjoint({'TX', 'RTP', 'DEMUX', 'FRAME', 'PRESENT'}))
        self.assertTrue(in_order(cases['damaged'], 'RTP', 'DEMUX', 'DECODER_ERROR'))
        self.assertNotIn('FRAME', cases['damaged'])
        self.assertIn('FRAME', cases['decoder'])
        self.assertNotIn('PRESENT', cases['decoder'])
        self.assertIn('PRESENT', cases['present'])

    def test_inbound_retransmission_and_connection_generation(self):
        cases = vectors()
        flow = cases['inbound']
        self.assertTrue(in_order(flow, 'INVITE', 'RESERVE', '200', 'INVITE', '200', 'ACK',
                                 'TX', 'LATE_CANCEL', 'TX', 'BYE', 'FREE'))
        self.assertEqual((flow.count('RESERVE'), flow.count('FREE')), (1, 1))
        self.assertEqual(cases['no-ack'], ['INVITE', 'RESERVE', '200', 'ACK_TIMEOUT', 'FREE', 'LATE_ACK'])
        tcp = cases['reconnect']
        self.assertTrue(in_order(tcp, 'TCP7', 'REGISTER7', '200@7', 'HEARTBEAT7', 'EOF7', 'FREE7',
                                 'TCP8', 'REGISTER8', '200@8', 'LATE_200@7', 'QUERY8', '200@8'))
        self.assertNotIn('FREE8', tcp)

    def test_all_zlm_actions_keep_their_resource_identity(self):
        api = exchanges('control.http')
        evidence = exchanges('evidence.http')
        for name, steps in vectors().items():
            if not steps[0].startswith('open-'):
                continue
            with self.subTest(name=name):
                _, owner, bound = api[steps[0]]
                key = {k: owner[k] for k in ('app', 'vhost', 'stream_id')}
                for action in steps[1:]:
                    if action in api:
                        self.assertEqual({k: api[action][1][k] for k in key}, key)
                    if action == 'timeout':
                        hook = evidence[action][1]
                        self.assertEqual({k: hook[k] for k in key}, key)
                        self.assertEqual(hook['tcp_mode'], int(owner['tcp_mode']))
                        self.assertEqual(hook['local_port'], bound['port'])
                    if action in api and api[action][2].get('hit') == 0:
                        self.assertTrue(in_order(steps, action, 'ports', 'FREE'))
                        self.assertEqual(evidence['ports'][2]['code'], 0)
                        for item in evidence['ports'][2]['data']:
                            self.assertNotEqual({k: item[k] for k in key}, key)
                            self.assertNotEqual(item['port'], bound['port'])
