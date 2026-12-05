import Native from '../DeviceLinkModule';
import type { MdnsService } from '../types';
import { newId, sleep } from '../utils/bytes';

/** Common service types. Add any you use to NSBonjourServices on iOS (the config plugin does these). */
export const ServiceTypes = {
  ipp: '_ipp._tcp',
  ipps: '_ipps._tcp',
  rawPrinter: '_pdl-datastream._tcp',
  lpd: '_printer._tcp',
  rtsp: '_rtsp._tcp',
  http: '_http._tcp',
  ptpip: '_ptp._tcp',
} as const;

/** Browse continuously. Returns a stop function. */
export async function browseServices(
  type: string,
  handlers: { onFound: (service: MdnsService) => void; onLost?: (name: string) => void }
): Promise<() => void> {
  const browseId = newId();
  const subscriptions = [
    Native.addListener('onServiceFound', ({ browseId: id, ...service }) => {
      if (id === browseId) handlers.onFound(service);
    }),
    Native.addListener('onServiceLost', (e) => {
      if (e.browseId === browseId) handlers.onLost?.(e.name);
    }),
  ];
  try {
    await Native.mdnsStart(browseId, type);
  } catch (error) {
    subscriptions.forEach((s) => s.remove());
    throw error;
  }
  return () => {
    subscriptions.forEach((s) => s.remove());
    Native.mdnsStop(browseId);
  };
}

/** Browse for `timeoutMs` and return what was found. */
export async function discoverServices(type: string, timeoutMs = 3_000): Promise<MdnsService[]> {
  const found = new Map<string, MdnsService>();
  const stop = await browseServices(type, {
    onFound: (s) => found.set(s.name, s),
    onLost: (name) => found.delete(name),
  });
  await sleep(timeoutMs);
  stop();
  return [...found.values()];
}
