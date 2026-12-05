import type { EventSubscription } from 'expo-modules-core';

import Native from './DeviceLinkModule';
import type { BleDevice, BleService, Bytes } from './types';
import { fromBase64, toBase64, toBytes } from './utils/bytes';

/** Expands 16/32-bit Bluetooth UUIDs to the full lowercase 128-bit form. */
export function fullUuid(uuid: string): string {
  const u = uuid.toLowerCase();
  if (/^[0-9a-f]{4}$/.test(u)) return `0000${u}-0000-1000-8000-00805f9b34fb`;
  if (/^[0-9a-f]{8}$/.test(u)) return `${u}-0000-1000-8000-00805f9b34fb`;
  return u;
}

export class BleConnection {
  private queue: Promise<unknown> = Promise.resolve();
  private disconnectListeners = new Set<(error?: Error) => void>();
  private subscription: EventSubscription;

  constructor(
    readonly deviceId: string,
    readonly mtu: number,
    readonly services: BleService[]
  ) {
    this.subscription = Native.addListener('onBleDisconnect', (e) => {
      if (e.deviceId !== deviceId) return;
      this.subscription.remove();
      this.disconnectListeners.forEach((l) => l(e.error ? new Error(e.error) : undefined));
    });
  }

  /** Writes `data`, split into MTU-sized chunks. Operations on one device run one at a time. */
  write(service: string, characteristic: string, data: Bytes, options: { withResponse?: boolean } = {}) {
    const bytes = toBytes(data);
    const chunkSize = Math.max(20, this.mtu - 3);
    return this.enqueue(async () => {
      for (let offset = 0; offset < bytes.length; offset += chunkSize) {
        await Native.bleWrite(
          this.deviceId,
          fullUuid(service),
          fullUuid(characteristic),
          toBase64(bytes.subarray(offset, offset + chunkSize)),
          options.withResponse ?? false
        );
      }
    });
  }

  /** Enables notifications/indications. Resolves with a function that turns them off. */
  async subscribe(
    service: string,
    characteristic: string,
    listener: (data: Uint8Array) => void
  ): Promise<() => Promise<void>> {
    const s = fullUuid(service);
    const c = fullUuid(characteristic);
    const sub = Native.addListener('onBleNotify', (e) => {
      if (e.deviceId === this.deviceId && fullUuid(e.service) === s && fullUuid(e.characteristic) === c) {
        listener(fromBase64(e.data));
      }
    });
    try {
      await this.enqueue(() => Native.bleSetNotify(this.deviceId, s, c, true));
    } catch (error) {
      sub.remove();
      throw error;
    }
    return async () => {
      sub.remove();
      await this.enqueue(() => Native.bleSetNotify(this.deviceId, s, c, false));
    };
  }

  /** Called when the device drops the connection. Not called for disconnect(). */
  onDisconnect(listener: (error?: Error) => void): () => void {
    this.disconnectListeners.add(listener);
    return () => this.disconnectListeners.delete(listener);
  }

  disconnect(): void {
    this.subscription.remove();
    this.disconnectListeners.clear();
    Native.bleDisconnect(this.deviceId);
  }

  private enqueue<T>(op: () => Promise<T>): Promise<T> {
    const next = this.queue.then(op, op);
    this.queue = next.catch(() => undefined);
    return next;
  }
}

export const Ble = {
  /** Starts scanning. Returns a function that stops it. Android: request permissions first. */
  startScan(onDevice: (device: BleDevice) => void, serviceUuids: string[] = []): () => void {
    const sub = Native.addListener('onBleDevice', onDevice);
    try {
      Native.bleStartScan(serviceUuids.map(fullUuid));
    } catch (error) {
      sub.remove();
      throw error;
    }
    return () => {
      sub.remove();
      Native.bleStopScan();
    };
  },

  async connect(deviceId: string): Promise<BleConnection> {
    const { mtu, services } = await Native.bleConnect(deviceId);
    return new BleConnection(
      deviceId,
      mtu,
      services.map((s) => ({
        uuid: fullUuid(s.uuid),
        characteristics: s.characteristics.map((c) => ({ ...c, uuid: fullUuid(c.uuid) })),
      }))
    );
  },
};
