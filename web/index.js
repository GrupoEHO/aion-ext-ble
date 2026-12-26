// AION #EXT Web Bluetooth implementation: aion/ble@1.0.0
const devices = new Map();

export async function scan(_timeout_ms) {
  if (!navigator.bluetooth) throw new Error('ble_unavailable: Web Bluetooth API unavailable');
  const dev = await navigator.bluetooth.requestDevice({ acceptAllDevices: true });
  devices.set(dev.id, dev);
  return [{ id: dev.id, name: dev.name || '', rssi: 0 }];
}

export async function connect(device_id) {
  const dev = devices.get(String(device_id));
  if (!dev || !dev.gatt) throw new Error('connect_failed: device not scanned');
  await dev.gatt.connect();
  return true;
}

export async function read(device_id, service_uuid, char_uuid) {
  const dev = devices.get(String(device_id));
  if (!dev || !dev.gatt || !dev.gatt.connected) throw new Error('io_error: not connected');
  const svc = await dev.gatt.getPrimaryService(service_uuid);
  const chr = await svc.getCharacteristic(char_uuid);
  const dv = await chr.readValue();
  const bytes = new Uint8Array(dv.buffer, dv.byteOffset, dv.byteLength);
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}

export async function write(device_id, service_uuid, char_uuid, data_b64) {
  const dev = devices.get(String(device_id));
  if (!dev || !dev.gatt || !dev.gatt.connected) throw new Error('io_error: not connected');
  const svc = await dev.gatt.getPrimaryService(service_uuid);
  const chr = await svc.getCharacteristic(char_uuid);
  const raw = atob(String(data_b64 || ''));
  const bytes = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
  await chr.writeValue(bytes);
  return true;
}

export function disconnect(device_id) {
  const dev = devices.get(String(device_id));
  if (dev && dev.gatt && dev.gatt.connected) dev.gatt.disconnect();
}
