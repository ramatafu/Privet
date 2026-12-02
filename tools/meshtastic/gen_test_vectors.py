#!/usr/bin/env python3
"""Генерирует тестовые векторы протокола Meshtastic официальным protoc из network/proto.

Запуск из корня репозитория:  python tools/meshtastic/gen_test_vectors.py
Требуется:  pip install grpcio-tools protobuf
Результат:  network/src/test/java/com/ramka/network/mesh/MeshtasticVectors.kt
"""
import os, subprocess, sys, tempfile, importlib

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
PROTO = os.path.join(ROOT, 'network', 'proto')
OUT = os.path.join(ROOT, 'network', 'src', 'test', 'java', 'com', 'ramka', 'network', 'mesh', 'MeshtasticVectors.kt')

tmp = tempfile.mkdtemp()
protos = sorted('meshtastic/' + f for f in os.listdir(os.path.join(PROTO, 'meshtastic')) if f.endswith('.proto'))
subprocess.check_call([sys.executable, '-m', 'grpc_tools.protoc', '-I', PROTO, '--python_out', tmp] + protos)
open(os.path.join(tmp, 'meshtastic', '__init__.py'), 'w').close()
sys.path.insert(0, tmp)
mesh = importlib.import_module('meshtastic.mesh_pb2')
ports = importlib.import_module('meshtastic.portnums_pb2')

vectors = {}

def add(name, msg):
    vectors[name] = msg.SerializeToString().hex()

PRIVATE = ports.PortNum.Value('PRIVATE_APP')
NODEINFO = ports.PortNum.Value('NODEINFO_APP')
TEXT = ports.PortNum.Value('TEXT_MESSAGE_APP')
assert PRIVATE == 256

# ---- ToRadio ----
t = mesh.ToRadio(); t.want_config_id = 69420; add('TO_WANT_CONFIG', t)
t = mesh.ToRadio(); t.heartbeat.nonce = 7; add('TO_HEARTBEAT', t)
t = mesh.ToRadio(); t.heartbeat.SetInParent(); add('TO_HEARTBEAT_EMPTY', t)
t = mesh.ToRadio(); t.disconnect = True; add('TO_DISCONNECT', t)
t = mesh.ToRadio()
t.packet.to = 0xA1B2C3D4; t.packet.id = 0x11223344; t.packet.want_ack = True; t.packet.hop_limit = 3; t.packet.channel = 0
t.packet.decoded.portnum = PRIVATE; t.packet.decoded.payload = bytes(range(0, 60))
add('TO_PACKET_PRIVATE', t)
t = mesh.ToRadio()
t.packet.to = 0x00000001; t.packet.id = 1; t.packet.decoded.portnum = PRIVATE; t.packet.decoded.payload = b'x'
add('TO_PACKET_MINIMAL', t)

# ---- FromRadio ----
f = mesh.FromRadio(); f.id = 1; f.my_info.my_node_num = 0xAAAAAAAA; f.my_info.reboot_count = 3; f.my_info.nodedb_count = 12
add('FROM_MY_INFO', f)
f = mesh.FromRadio(); f.id = 2; f.node_info.num = 0xBBBBBBBB
f.node_info.user.id = '!bbbbbbbb'; f.node_info.user.long_name = 'Борис (Heltec)'; f.node_info.user.short_name = 'БОР'
f.node_info.user.hw_model = 43; f.node_info.user.public_key = bytes(range(32)); f.node_info.snr = 5.5; f.node_info.last_heard = 1700000000
f.node_info.hops_away = 0; f.node_info.is_favorite = True
add('FROM_NODE_INFO', f)
f = mesh.FromRadio(); f.id = 3; f.config_complete_id = 69420; add('FROM_CONFIG_COMPLETE', f)
f = mesh.FromRadio(); f.id = 4; f.rebooted = True; add('FROM_REBOOTED', f)
f = mesh.FromRadio(); f.id = 5
f.packet.__setattr__('from', 0xBBBBBBBB); f.packet.to = 0xAAAAAAAA; f.packet.id = 0x01020304; f.packet.rx_time = 1700000001
f.packet.rx_snr = -7.25; f.packet.rx_rssi = -101; f.packet.hop_limit = 2; f.packet.hop_start = 3
f.packet.decoded.portnum = PRIVATE; f.packet.decoded.payload = bytes(range(100, 200)); f.packet.decoded.request_id = 0
add('FROM_PACKET_PRIVATE', f)
f = mesh.FromRadio(); f.id = 6
f.packet.__setattr__('from', 0xBBBBBBBB); f.packet.to = 0xFFFFFFFF; f.packet.id = 9
f.packet.decoded.portnum = PRIVATE; f.packet.decoded.payload = b'broadcast'
add('FROM_PACKET_BROADCAST', f)
f = mesh.FromRadio(); f.id = 7
f.packet.__setattr__('from', 0xBBBBBBBB); f.packet.to = 0xAAAAAAAA; f.packet.id = 10
f.packet.decoded.portnum = TEXT; f.packet.decoded.payload = 'привет'.encode()
add('FROM_PACKET_TEXT', f)
f = mesh.FromRadio(); f.id = 8
f.packet.__setattr__('from', 0xBBBBBBBB); f.packet.to = 0xAAAAAAAA; f.packet.id = 11; f.packet.encrypted = bytes(range(40))
add('FROM_PACKET_ENCRYPTED', f)
u = mesh.User(); u.id = '!cccccccc'; u.long_name = 'Carol'; u.short_name = 'CRL'; u.hw_model = 43; u.public_key = bytes(range(32, 64))
f = mesh.FromRadio(); f.id = 9
f.packet.__setattr__('from', 0xCCCCCCCC); f.packet.to = 0xFFFFFFFF; f.packet.id = 12
f.packet.decoded.portnum = NODEINFO; f.packet.decoded.payload = u.SerializeToString()
add('FROM_PACKET_NODEINFO', f)
f = mesh.FromRadio(); f.id = 10; f.queueStatus.res = 0; f.queueStatus.free = 15; f.queueStatus.maxlen = 16; f.queueStatus.mesh_packet_id = 0x11223344
add('FROM_QUEUE_OK', f)
f = mesh.FromRadio(); f.id = 11; f.queueStatus.res = 8; f.queueStatus.free = 0; f.queueStatus.maxlen = 16; f.queueStatus.mesh_packet_id = 0x11223344
add('FROM_QUEUE_FULL', f)
# сообщения, которые клиент не разбирает и должен пропустить целиком
f = mesh.FromRadio(); f.id = 12; f.config.device.role = 0; f.config.device.serial_enabled = True; add('FROM_CONFIG_SKIPPED', f)
f = mesh.FromRadio(); f.id = 13; f.channel.index = 0; f.channel.settings.name = 'LongFast'; f.channel.settings.psk = b'\x01'; add('FROM_CHANNEL_SKIPPED', f)
f = mesh.FromRadio(); f.id = 14; f.metadata.firmware_version = '2.7.15.abc123'; f.metadata.hw_model = 43; add('FROM_METADATA_SKIPPED', f)
u2 = mesh.User(); u2.id = '!dddddddd'; u2.long_name = 'Only long name'; add('USER_MINIMAL', u2)
add('USER_FULL', u)

os.makedirs(os.path.dirname(OUT), exist_ok=True)
with open(OUT, 'w', encoding='utf-8', newline='\n') as out:
    out.write('package com.ramka.network.mesh\n\n')
    out.write('// АВТОГЕНЕРАЦИЯ: tools/meshtastic/gen_test_vectors.py (официальный protoc, network/proto, тег v2.7.26). Не править вручную.\n')
    out.write('internal object MeshtasticVectors {\n')
    for k, v in vectors.items():
        out.write('    const val %s = "%s"\n' % (k, v))
    out.write('}\n')
print('written', OUT, len(vectors), 'vectors')
