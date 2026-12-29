import 'package:flutter/services.dart';
import '../models/printer_info.dart';

class ThermalPrinterPlatform {
  static const MethodChannel _channel = MethodChannel('flutter_thermal_printer_plus');

  static void Function(List<PrinterInfo>)? _onBluetoothDevicesFound;

  static Future<void> _handleNativeCall(MethodCall call) async {
    if (call.method == 'onBluetoothDevicesFound') {
      _onBluetoothDevicesFound?.call(_parseDevices(call.arguments as List<dynamic>));
    }
  }

  static List<PrinterInfo> _parseDevices(List<dynamic> devices) {
    return devices.map((device) => PrinterInfo.fromMap(Map<String, dynamic>.from(device))).toList();
  }

  // Bluetooth methods
  /// [onDevicesFound] receives the list found so far each time it changes,
  /// starting with the paired devices; the future completes when the scan ends.
  static Future<List<PrinterInfo>> scanBluetoothDevices({
    void Function(List<PrinterInfo>)? onDevicesFound,
  }) async {
    _onBluetoothDevicesFound = onDevicesFound;
    _channel.setMethodCallHandler(_handleNativeCall);
    try {
      final List<dynamic> devices = await _channel.invokeMethod('scanBluetooth');
      return _parseDevices(devices);
    } on PlatformException catch (e) {
      throw Exception('Failed to scan Bluetooth devices: ${e.message}');
    }
  }

  // Stop Bluetooth scanning
  static Future<bool> stopBluetoothScan() async {
    try {
      return await _channel.invokeMethod('stopBluetoothScan');
    } on PlatformException catch (e) {
      throw Exception('Failed to stop Bluetooth scan: ${e.message}');
    }
  }

  static Future<bool> connectBluetooth(String address) async {
    try {
      return await _channel.invokeMethod('connectBluetooth', {'address': address});
    } on PlatformException catch (e) {
      throw Exception('Failed to connect Bluetooth: ${e.message}');
    }
  }

  static Future<bool> disconnectBluetooth() async {
    try {
      return await _channel.invokeMethod('disconnectBluetooth');
    } on PlatformException catch (e) {
      throw Exception('Failed to disconnect Bluetooth: ${e.message}');
    }
  }

  // WiFi methods
  static Future<List<PrinterInfo>> scanWifiPrinters() async {
    try {
      final List<dynamic> printers = await _channel.invokeMethod('scanWifi');
      return printers.map((printer) => PrinterInfo.fromMap(Map<String, dynamic>.from(printer))).toList();
    } on PlatformException catch (e) {
      throw Exception('Failed to scan WiFi printers: ${e.message}');
    }
  }

  // Stop WiFi scanning
  static Future<bool> stopWifiScan() async {
    try {
      return await _channel.invokeMethod('stopWifiScan');
    } on PlatformException catch (e) {
      throw Exception('Failed to stop WiFi scan: ${e.message}');
    }
  }

  static Future<bool> connectWifi(String ip, int port) async {
    try {
      return await _channel.invokeMethod('connectWifi', {'ip': ip, 'port': port});
    } on PlatformException catch (e) {
      throw Exception('Failed to connect WiFi: ${e.message}');
    }
  }

  static Future<bool> disconnectWifi() async {
    try {
      return await _channel.invokeMethod('disconnectWifi');
    } on PlatformException catch (e) {
      throw Exception('Failed to disconnect WiFi: ${e.message}');
    }
  }

  // USB methods
  static Future<List<PrinterInfo>> getUsbDevices() async {
    try {
      final List<dynamic> devices = await _channel.invokeMethod('getUsbDevices');
      return devices.map((device) => PrinterInfo.fromMap(Map<String, dynamic>.from(device))).toList();
    } on PlatformException catch (e) {
      throw Exception('Failed to get USB devices: ${e.message}');
    }
  }

  static Future<bool> connectUsb(String deviceName) async {
    try {
      return await _channel.invokeMethod('connectUsb', {'deviceName': deviceName});
    } on PlatformException catch (e) {
      throw Exception('Failed to connect USB: ${e.message}');
    }
  }

  // Print method
  static Future<bool> printBytes(List<int> bytes) async {
    try {
      return await _channel.invokeMethod('print', {'bytes': bytes});
    } on PlatformException catch (e) {
      throw Exception('Failed to print: ${e.message}');
    }
  }

  // Connection status
  static Future<bool> isConnected() async {
    try {
      return await _channel.invokeMethod('isConnected');
    } on PlatformException catch (e) {
      throw Exception('Failed to check connection: ${e.message}');
    }
  }

  // Check if scanning is active
  static Future<bool> isScanning() async {
    try {
      return await _channel.invokeMethod('isScanning');
    } on PlatformException catch (e) {
      throw Exception('Failed to check scanning status: ${e.message}');
    }
  }

  // Stop all scanning
  static Future<bool> stopAllScanning() async {
    try {
      return await _channel.invokeMethod('stopAllScanning');
    } on PlatformException catch (e) {
      throw Exception('Failed to stop all scanning: ${e.message}');
    }
  }
}