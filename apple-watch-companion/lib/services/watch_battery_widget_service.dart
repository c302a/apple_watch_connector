import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../models/watch_telemetry.dart';

/// Keeps the Android home-screen Watch Battery widget in sync with the latest
/// observed Watch telemetry battery reading. Widget state is written to
/// app-private Android storage and never includes pairing identifiers or
/// telemetry history.
final class WatchBatteryWidgetService {
  WatchBatteryWidgetService._();

  static const String channelName =
      'dev.applewatchandroid.companion/battery_widget';
  static const MethodChannel _channel = MethodChannel(channelName);

  /// Optional test hook overriding MethodChannel invocations while preserving
  /// Android platform gating and payload construction.
  @visibleForTesting
  static Future<void> Function(String method, Object? arguments)?
      debugInvokeOverride;

  static bool get _isAndroid =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  /// Builds the minimal widget snapshot payload (battery level, optional
  /// charging flag, observation stamp, and `allowOlder`). Returns `null` when
  /// no battery reading was observed so the widget never wipes an existing
  /// snapshot or fabricates zeroes.
  static Map<String, Object?>? payloadFromTelemetry(
    WatchTelemetry telemetry, {
    bool allowOlder = false,
  }) {
    final level = telemetry.batteryLevel;
    final observedAt = telemetry.observedAt;
    if (level == null || observedAt == null) return null;
    return <String, Object?>{
      'batteryLevel': level,
      if (telemetry.isCharging != null) 'isCharging': telemetry.isCharging,
      'observedAtMs': observedAt,
      'allowOlder': allowOlder,
    };
  }

  /// Pushes the latest battery reading to the Android home-screen widget.
  /// Missing readings are a no-op; only unpair / pair switch calls [clear].
  static Future<void> update(
    WatchTelemetry telemetry, {
    bool allowOlder = false,
  }) async {
    if (!_isAndroid) return;
    final payload = payloadFromTelemetry(telemetry, allowOlder: allowOlder);
    if (payload == null) return;
    try {
      await _invoke('update', payload);
    } on MissingPluginException {
      // Non-Android shells and unit tests without the native adapter.
    } on PlatformException catch (error) {
      debugPrint('Battery widget update skipped: ${error.code}');
    }
  }

  /// Removes the stored snapshot and renders the widget's empty state.
  static Future<void> clear() async {
    if (!_isAndroid) return;
    try {
      await _invoke('clear');
    } on MissingPluginException {
      // Non-Android shells and unit tests without the native adapter.
    } on PlatformException catch (error) {
      debugPrint('Battery widget clear skipped: ${error.code}');
    }
  }

  static Future<void> _invoke(String method, [Object? arguments]) {
    final override = debugInvokeOverride;
    if (override != null) {
      return override(method, arguments);
    }
    return _channel.invokeMethod<void>(method, arguments);
  }
}