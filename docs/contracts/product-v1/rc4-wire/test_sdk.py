"""Offline SDK input checks. Inspect class files only, never load or start the SDK."""
import hashlib
import os
from pathlib import Path
import subprocess
import unittest
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
GROUP = 'io.github.lunasaw'
SIP = ('sip-common', 'gb28181-common', 'gb28181-client', 'gb28181-server')
ONVIF = ('onvif-client', 'onvif-server')
REPO = Path(os.environ.get('M2_REPO', Path.home() / '.m2/repository'))


class Dependencies(unittest.TestCase):
    def test_pom_and_resolved_inputs(self):
        pom = ET.parse(HERE.parents[3] / 'pom.xml')
        self.assertEqual(pom.findtext('{*}properties/{*}sip.version'), '1.8.12')
        self.assertEqual(pom.findtext('{*}properties/{*}onvif.version'), '0.1.4')
        direct = {d.findtext('{*}artifactId'): d.findtext('{*}version')
                  for d in pom.findall('{*}dependencies/{*}dependency')
                  if d.findtext('{*}groupId') == GROUP}
        for artifact in SIP[1:] + ONVIF:
            self.assertEqual(direct[artifact], '${sip.version}' if artifact in SIP else '${onvif.version}')
        self.assertNotIn('sip-common', direct)
        lock = HERE / 'sdk.sha256'
        self.assertTrue(lock.is_file(), 'missing native SDK input hashes')
        files = {}
        for row in lock.read_text().splitlines():
            digest, path = row.split()
            jar = REPO / 'io/github/lunasaw' / path
            self.assertTrue(jar.is_file(), path)
            self.assertEqual(hashlib.sha256(jar.read_bytes()).hexdigest(), digest, path)
            files[path] = jar
        expected = {f'{name}/{ver}/{name}-{ver}.jar'
                    for names, ver in ((SIP, '1.8.12'), (ONVIF, '0.1.4')) for name in names}
        self.assertEqual(set(files), expected)
        self.assertEqual(len(lock.read_text().splitlines()), len(expected))
        methods = {
            'sip.common.layer.SipLayer': ['getTcpSipProvider', 'getUdpSipProvider', 'addListeningPoint'],
            'gb28181.common.sdp.Gb28181SdpParser': ['parse'],
            'gbproxy.client.transmit.cmd.ClientCommandSender': [
                'sendRegisterCommand', 'sendKeepaliveCommand', 'sendCatalogCommandBatched', 'sendAlarmNotify'],
            'gbproxy.server.transmit.cmd.ServerCommandSender': [
                'deviceCatalogQuery', 'deviceControlPtzCmd', 'deviceInvitePlay', 'deviceAck', 'deviceBye'],
            'onvif.client.Discovery': ['unicast'],
            'onvif.client.OnvifClient': ['services', 'profiles', 'streamUri', 'deviceInformation'],
            'onvif.client.PtzClient': ['stop', 'status'],
            'onvif.client.EventClient': ['subscribe', 'pullDetailed', 'renew', 'unsubscribe'],
            'onvif.client.RecordingClient': ['search', 'replayUri'],
            'onvif.server.OnvifServer': ['start', 'subscriptionCount', 'close'],
            'onvif.server.MediaProvider': ['profiles', 'stream'],
            'onvif.server.PtzPort': ['move', 'stop', 'status'],
        }
        classes = [GROUP + '.' + name for name in methods]
        out = subprocess.check_output(['javap', '-public', '-classpath',
                                       os.pathsep.join(map(str, files.values())), *classes], text=True)
        for cls, names in zip(classes, methods.values()):
            signatures = out.split(' ' + cls + ' ', 1)[1].split('}', 1)[0]
            for name in names:
                self.assertIn(' ' + name + '(', signatures, cls)
