import { Platform } from 'react-native';
import type { EventSubscription } from 'expo-modules-core';

import Native from './DeviceLinkModule';
import type { Bytes, UsbDevice } from './types';
import { fromBase64, newId, toBase64, toBytes } from './utils/bytes';

export class UsbConnection {
  readonly id = newId();
  private listeners = new Set<(data: Uint8Array) => void>();
  private subscription: EventSubscription;

  constructor(readonly device: string) {
    this.subscription = Native.addListener('onUsbData', (e) => {
      if (e.id !== this.id) return;
      const bytes = fromBase64(e.data);
      this.listeners.forEach((l) => l(bytes));
    });
  }

  onData(listener: (data: Uint8Array) => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  write(data: Bytes): Promise<void> {
    return Native.usbWrite(this.id, toBase64(toBytes(data)));
  }

  close(): void {
    this.subscription.remove();
    this.listeners.clear();
    Native.usbClose(this.id);
  }
}

/** USB host access. Android only: iOS does not allow generic USB devices. */
export const Usb = {
  isSupported: Platform.OS === 'android',

  list(): UsbDevice[] {
    return Platform.OS === 'android' ? Native.usbList() : [];
  },

  /** Shows the system permission dialog if needed. Resolves true if granted. */
  requestPermission(name: string): Promise<boolean> {
    return Native.usbRequestPermission(name);
  },

  /** Claims the first interface with a bulk OUT endpoint (printer-class interfaces first). */
  async open(name: string): Promise<UsbConnection> {
    const connection = new UsbConnection(name);
    try {
      await Native.usbOpen(connection.id, name);
    } catch (error) {
      connection.close();
      throw error;
    }
    return connection;
  },
};
