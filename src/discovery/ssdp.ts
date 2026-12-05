import { UdpSocket } from '../transports/UdpSocket';
import { sleep, utf8Decode } from '../utils/bytes';

export type SsdpResponse = {
  host: string;
  location?: string;
  server?: string;
  st?: string;
  usn?: string;
  headers: Record<string, string>;
};

/**
 * SSDP / UPnP discovery (UDP 1900). Pure JavaScript on top of the native UDP socket.
 * On iOS this needs the com.apple.developer.networking.multicast entitlement.
 */
export async function ssdpSearch(
  options: { searchTarget?: string; timeoutMs?: number } = {}
): Promise<SsdpResponse[]> {
  const { searchTarget = 'ssdp:all', timeoutMs = 3_000 } = options;
  const socket = await UdpSocket.bind({ broadcast: true });
  const results = new Map<string, SsdpResponse>();
  try {
    socket.onMessage(({ data, host }) => {
      const headers: Record<string, string> = {};
      for (const line of utf8Decode(data).split('\r\n').slice(1)) {
        const i = line.indexOf(':');
        if (i > 0) headers[line.slice(0, i).trim().toLowerCase()] = line.slice(i + 1).trim();
      }
      const key = headers.usn ?? `${host}|${headers.location ?? ''}`;
      results.set(key, {
        host,
        location: headers.location,
        server: headers.server,
        st: headers.st,
        usn: headers.usn,
        headers,
      });
    });
    const request = [
      'M-SEARCH * HTTP/1.1',
      'HOST: 239.255.255.250:1900',
      'MAN: "ssdp:discover"',
      'MX: 2',
      `ST: ${searchTarget}`,
      '',
      '',
    ].join('\r\n');
    await socket.send(request, '239.255.255.250', 1900);
    await sleep(timeoutMs);
  } finally {
    socket.close();
  }
  return [...results.values()];
}
