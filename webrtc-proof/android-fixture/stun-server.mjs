import { createSocket } from 'node:dgram';

const socket = createSocket('udp4');
socket.on('message', (message, remote) => {
  if (message.length < 20 || message.readUInt16BE(0) !== 1 || message.readUInt32BE(4) !== 0x2112a442) return;
  const response = Buffer.alloc(32);
  response.writeUInt16BE(0x0101, 0);
  response.writeUInt16BE(12, 2);
  message.copy(response, 4, 4, 20);
  response.writeUInt16BE(0x0020, 20);
  response.writeUInt16BE(8, 22);
  response[25] = 1;
  response.writeUInt16BE(remote.port ^ 0x2112, 26);
  response.writeUInt32BE((0xc633640a ^ 0x2112a442) >>> 0, 28);
  socket.send(response, remote.port, remote.address);
});
socket.bind(34789, '127.0.0.1', () => process.stdout.write('synthetic STUN fixture ready\n'));
