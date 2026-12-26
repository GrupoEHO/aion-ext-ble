package dev.aion.ext.ble;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.util.Base64;
import dev.aion.ext.AionExtHost;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Native Android Bluetooth Low Energy (BLE) service for AION (`aion/ble@1.0.0`).
 */
public final class AionBleService {
    private static final Map<String, BluetoothGatt> ACTIVE_GATT = new ConcurrentHashMap<>();
    private static final Map<String, AtomicReference<byte[]>> LAST_READ = new ConcurrentHashMap<>();
    private static final Map<String, CountDownLatch> IO_LATCH = new ConcurrentHashMap<>();

    private AionBleService() {}

    public static Object invoke(AionExtHost host, String method, JSONArray args) throws Exception {
        if (host == null || host.getActivity() == null) {
            throw new IllegalStateException("ble_unavailable: Android Activity is unavailable");
        }
        Activity activity = host.getActivity();
        BluetoothManager bm = (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            throw new IllegalStateException("ble_unavailable: Bluetooth adapter is unavailable or disabled");
        }
        switch (method) {
            case "scan": {
                int timeoutMs = args != null && args.length() > 0 && !args.isNull(0)
                    ? Math.max(500, Math.min(args.optInt(0, 3000), 15000))
                    : 3000;
                return scanDevices(adapter, timeoutMs);
            }
            case "connect": {
                String deviceId = args != null ? args.optString(0, "") : "";
                return connectDevice(activity, adapter, deviceId);
            }
            case "read": {
                String deviceId = args.optString(0, "");
                String svcUuid = args.optString(1, "");
                String chrUuid = args.optString(2, "");
                return readChar(deviceId, svcUuid, chrUuid);
            }
            case "write": {
                String deviceId = args.optString(0, "");
                String svcUuid = args.optString(1, "");
                String chrUuid = args.optString(2, "");
                String b64 = args.optString(3, "");
                return writeChar(deviceId, svcUuid, chrUuid, Base64.decode(b64, Base64.DEFAULT));
            }
            case "disconnect": {
                String deviceId = args != null ? args.optString(0, "") : "";
                BluetoothGatt gatt = ACTIVE_GATT.remove(deviceId);
                if (gatt != null) {
                    gatt.disconnect();
                    gatt.close();
                }
                return null;
            }
            default:
                throw new IllegalArgumentException("Unknown aion/ble method: " + method);
        }
    }

    private static JSONArray scanDevices(BluetoothAdapter adapter, int timeoutMs) throws Exception {
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) throw new IllegalStateException("ble_unavailable: BLE scanner unavailable");
        Map<String, JSONObject> found = new ConcurrentHashMap<>();
        ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice dev = result.getDevice();
                if (dev == null || dev.getAddress() == null) return;
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("id", dev.getAddress());
                    obj.put("name", dev.getName() != null ? dev.getName() : "");
                    obj.put("rssi", result.getRssi());
                    found.put(dev.getAddress(), obj);
                } catch (Exception ignored) {}
            }
        };
        scanner.startScan(cb);
        try {
            Thread.sleep(timeoutMs);
        } finally {
            scanner.stopScan(cb);
        }
        JSONArray arr = new JSONArray();
        for (JSONObject obj : found.values()) arr.put(obj);
        return arr;
    }

    private static boolean connectDevice(Activity activity, BluetoothAdapter adapter, String deviceId) throws Exception {
        BluetoothDevice dev = adapter.getRemoteDevice(deviceId);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Boolean> connected = new AtomicReference<>(false);
        BluetoothGatt gatt = dev.connectGatt(activity, false, new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    ACTIVE_GATT.remove(deviceId);
                    latch.countDown();
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                connected.set(status == BluetoothGatt.GATT_SUCCESS);
                latch.countDown();
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                AtomicReference<byte[]> ref = LAST_READ.get(deviceId);
                if (ref != null && status == BluetoothGatt.GATT_SUCCESS) ref.set(c.getValue());
                CountDownLatch io = IO_LATCH.get(deviceId);
                if (io != null) io.countDown();
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                CountDownLatch io = IO_LATCH.get(deviceId);
                if (io != null) io.countDown();
            }
        });
        if (!latch.await(10, TimeUnit.SECONDS) || !Boolean.TRUE.equals(connected.get())) {
            if (gatt != null) gatt.close();
            throw new IllegalStateException("connect_failed: unable to connect to " + deviceId);
        }
        ACTIVE_GATT.put(deviceId, gatt);
        return true;
    }

    private static String readChar(String deviceId, String svcUuid, String chrUuid) throws Exception {
        BluetoothGatt gatt = ACTIVE_GATT.get(deviceId);
        if (gatt == null) throw new IllegalStateException("io_error: device not connected");
        BluetoothGattService svc = gatt.getService(UUID.fromString(svcUuid));
        if (svc == null) throw new IllegalStateException("io_error: service not found");
        BluetoothGattCharacteristic chr = svc.getCharacteristic(UUID.fromString(chrUuid));
        if (chr == null) throw new IllegalStateException("io_error: characteristic not found");
        AtomicReference<byte[]> ref = new AtomicReference<>(new byte[0]);
        CountDownLatch latch = new CountDownLatch(1);
        LAST_READ.put(deviceId, ref);
        IO_LATCH.put(deviceId, latch);
        if (!gatt.readCharacteristic(chr) || !latch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("io_error: characteristic read timed out");
        }
        byte[] data = ref.get();
        return Base64.encodeToString(data != null ? data : new byte[0], Base64.NO_WRAP);
    }

    @SuppressWarnings("deprecation")
    private static boolean writeChar(String deviceId, String svcUuid, String chrUuid, byte[] data) throws Exception {
        BluetoothGatt gatt = ACTIVE_GATT.get(deviceId);
        if (gatt == null) throw new IllegalStateException("io_error: device not connected");
        BluetoothGattService svc = gatt.getService(UUID.fromString(svcUuid));
        if (svc == null) throw new IllegalStateException("io_error: service not found");
        BluetoothGattCharacteristic chr = svc.getCharacteristic(UUID.fromString(chrUuid));
        if (chr == null) throw new IllegalStateException("io_error: characteristic not found");
        CountDownLatch latch = new CountDownLatch(1);
        IO_LATCH.put(deviceId, latch);
        chr.setValue(data);
        if (!gatt.writeCharacteristic(chr) || !latch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("io_error: characteristic write timed out");
        }
        return true;
    }
}
