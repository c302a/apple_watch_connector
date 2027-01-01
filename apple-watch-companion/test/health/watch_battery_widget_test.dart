@Tags(['unit'])
library;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:apple_watch_companion/models/watch_telemetry.dart';
import 'package:apple_watch_companion/providers/watch_provider.dart';
import 'package:apple_watch_companion/services/settings_storage.dart';
import 'package:apple_watch_companion/services/watch_battery_widget_service.dart';
import 'package:apple_watch_companion/services/watch_bridge_service.dart';
import '../support/fake_bridge_transport.dart';
import '../support/fake_watch_face_api.dart';

const _channel = MethodChannel(WatchBatteryWidgetService.channelName);

List<MethodCall> _mockBatteryWidgetChannel() {
  final calls = <MethodCall>[];
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  messenger.setMockMethodCallHandler(_channel, (call) async {
    calls.add(call);
    return true;
  });
  addTearDown(() => messenger.setMockMethodCallHandler(_channel, null));
  return calls;
}

Map<String, dynamic> _bridgePayload({
  String pairId = 'pair-a',
  int batteryLevel = 85,
  bool? isCharging,
  int observedAtMs = 1796137200000,
  bool includeTelemetry = true,
}) => {
  'connected': true,
  'hasPair': true,
  'pairId': pairId,
  'features': {'health': true},
  if (includeTelemetry) 'aboutObservedAt': observedAtMs,
  if (includeTelemetry) 'batteryLevel': batteryLevel,
  if (includeTelemetry && isCharging != null) 'isCharging': isCharging,
  if (includeTelemetry && isCharging != null) 'chargingObserved': true,
};

WatchTelemetry _telemetry({
  int? batteryLevel = 85,
  bool? isCharging,
  int? observedAt = 1796137200000,
}) => WatchTelemetry(
  batteryLevel: batteryLevel,
  isCharging: isCharging,
  observedAt: observedAt,
);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() {
    SharedPreferences.setMockInitialValues({});
    debugDefaultTargetPlatformOverride = TargetPlatform.android;
    WatchBatteryWidgetService.debugInvokeOverride = null;
  });

  tearDown(() {
    WatchBatteryWidgetService.debugInvokeOverride = null;
    debugDefaultTargetPlatformOverride = null;
  });

  test(
    'payloadFromTelemetry carries only battery fields plus allowOlder and strips history/ids',
    () {
      final payload = WatchBatteryWidgetService.payloadFromTelemetry(
        _telemetry(batteryLevel: 42, isCharging: true),
        allowOlder: true,
      );
      expect(payload, {
        'batteryLevel': 42,
        'isCharging': true,
        'observedAtMs': 1796137200000,
        'allowOlder': true,
      });
      expect(payload!.containsKey('pairId'), isFalse);
      expect(payload.containsKey('serialNumber'), isFalse);
      expect(payload.containsKey('numberOfApps'), isFalse);
    },
  );

  test('payloadFromTelemetry omits unobserved charging and returns null without a reading', () {
    // Unobserved charging flag is omitted rather than fabricated.
    expect(WatchBatteryWidgetService.payloadFromTelemetry(_telemetry()), {
      'batteryLevel': 85,
      'observedAtMs': 1796137200000,
      'allowOlder': false,
    });

    // No level observed -> no payload (never wipes or fabricates zeroes).
    expect(
      WatchBatteryWidgetService.payloadFromTelemetry(_telemetry(batteryLevel: null)),
      isNull,
    );

    // No observation stamp -> no payload (cannot order readings).
    expect(
      WatchBatteryWidgetService.payloadFromTelemetry(_telemetry(observedAt: null)),
      isNull,
    );
  });

  test('empty battery update is a no-op and never wipes existing snapshot', () async {
    final calls = _mockBatteryWidgetChannel();
    await WatchBatteryWidgetService.update(_telemetry(batteryLevel: null));
    expect(calls, isEmpty);
  });

  test('update, clear, and debugInvokeOverride respect Android-only gating', () async {
    final recorded = <(String, Object?)>[];
    WatchBatteryWidgetService.debugInvokeOverride = (method, args) async {
      recorded.add((method, args));
    };

    await WatchBatteryWidgetService.update(_telemetry(), allowOlder: true);
    await WatchBatteryWidgetService.clear();
    expect(recorded.map((e) => e.$1), ['update', 'clear']);
    expect((recorded.first.$2 as Map)['allowOlder'], isTrue);

    recorded.clear();
    debugDefaultTargetPlatformOverride = TargetPlatform.macOS;
    await WatchBatteryWidgetService.update(_telemetry(), allowOlder: true);
    await WatchBatteryWidgetService.clear();
    expect(recorded, isEmpty);
  });

  test('missing native handler and PlatformException are safely ignored', () async {
    await expectLater(WatchBatteryWidgetService.update(_telemetry()), completes);
    await expectLater(WatchBatteryWidgetService.clear(), completes);

    WatchBatteryWidgetService.debugInvokeOverride = (_, _) async {
      throw PlatformException(code: 'INVALID');
    };
    await expectLater(WatchBatteryWidgetService.update(_telemetry()), completes);
    await expectLater(WatchBatteryWidgetService.clear(), completes);
  });

  test(
    'WatchProvider pushes live battery readings with allowOlder=true and clears on pair switch, applied unpairWatch, and clearLocalPairing',
    () async {
      final calls = _mockBatteryWidgetChannel();
      final prefs = await SharedPreferences.getInstance();
      var unpairApplied = false;
      final transport = FakeBridgeTransport(
        onInvoke: (method, _) async {
          if (method == 'unpairWatch') {
            return {'status': unpairApplied ? 'APPLIED' : 'REJECTED'};
          }
          return {'status': 'QUEUED'};
        },
      );
      final bridge = WatchBridgeService(transport: transport);
      final provider = WatchProvider(
        storage: SettingsStorage(prefs),
        bridge: bridge,
        apiService: NoNetworkWatchFaceApi(),
      );
      addTearDown(() async {
        provider.dispose();
        bridge.dispose();
        await transport.close();
      });

      // Live battery event -> allowOlder: true with the observed reading.
      transport.publishConnection(_bridgePayload(batteryLevel: 85, isCharging: true));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls.map((c) => c.method), ['update']);
      expect((calls.single.arguments as Map)['batteryLevel'], 85);
      expect((calls.single.arguments as Map)['isCharging'], isTrue);
      expect((calls.single.arguments as Map)['observedAtMs'], 1796137200000);
      expect((calls.single.arguments as Map)['allowOlder'], isTrue);

      // Identical reading republished -> deduplicated, no second push.
      calls.clear();
      transport.publishConnection(_bridgePayload(batteryLevel: 85, isCharging: true));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls, isEmpty);

      // Pair switch -> clear then update with the new watch's reading.
      calls.clear();
      transport.publishConnection(
        _bridgePayload(
          pairId: 'pair-b',
          batteryLevel: 40,
          observedAtMs: 1796140800000,
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls.map((c) => c.method), ['clear', 'update']);
      expect((calls.last.arguments as Map)['batteryLevel'], 40);
      expect((calls.last.arguments as Map)['allowOlder'], isTrue);

      // Rejected unpairWatch does NOT clear the widget.
      calls.clear();
      unpairApplied = false;
      await provider.unpairWatch();
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls, isEmpty);

      // Applied unpairWatch clears the widget.
      unpairApplied = true;
      await provider.unpairWatch();
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls.map((c) => c.method), ['clear']);

      // clearLocalPairing clears the widget.
      calls.clear();
      await provider.clearLocalPairing();
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls.map((c) => c.method), ['clear']);
    },
  );

  test(
    'WatchProvider skips the widget when no battery telemetry is observed',
    () async {
      final calls = _mockBatteryWidgetChannel();
      final prefs = await SharedPreferences.getInstance();
      final transport = FakeBridgeTransport();
      final bridge = WatchBridgeService(transport: transport);
      final provider = WatchProvider(
        storage: SettingsStorage(prefs),
        bridge: bridge,
        apiService: NoNetworkWatchFaceApi(),
      );
      addTearDown(() async {
        provider.dispose();
        bridge.dispose();
        await transport.close();
      });

      // Connection without aboutObservedAt/batteryLevel -> no telemetry.
      transport.publishConnection(_bridgePayload(includeTelemetry: false));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls, isEmpty);

      // Battery arrives later -> single update.
      transport.publishConnection(_bridgePayload(batteryLevel: 12));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(calls.map((c) => c.method), ['update']);
      expect((calls.single.arguments as Map)['batteryLevel'], 12);
    },
  );
}