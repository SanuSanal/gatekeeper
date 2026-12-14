import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gatekeeper/src/app_controller.dart';
import 'package:gatekeeper/src/features/logs/log_filter.dart';
import 'package:gatekeeper/src/features/logs/logs_screen.dart';
import 'package:gatekeeper/src/platform/gatekeeper_platform.dart';

import 'fakes/fake_platform.dart';

void main() {
  final now = DateTime(2026, 12, 14, 21, 45);
  int at(Duration ago) => now.subtract(ago).millisecondsSinceEpoch;

  // Newest first, like the native log.
  final entries = [
    LogEntryMessage(timestamp: at(const Duration(minutes: 3)), category: 'CALL', message: 'Placing gate call (ENTER_WITH_CAR_BLUETOOTH)'),
    LogEntryMessage(timestamp: at(const Duration(minutes: 3)), category: 'GEOFENCE', message: 'ENTER geofence'),
    LogEntryMessage(timestamp: at(const Duration(hours: 2)), category: 'BLUETOOTH', message: 'Car Bluetooth connected'),
    LogEntryMessage(timestamp: at(const Duration(hours: 23)), category: 'GEOFENCE', message: 'EXIT geofence'),
    LogEntryMessage(timestamp: at(const Duration(days: 3)), category: 'ERROR', message: 'Gate call not placed: SIM missing'),
    LogEntryMessage(timestamp: at(const Duration(days: 10)), category: 'SYSTEM', message: 'Monitoring started'),
  ];

  List<String> messages(LogFilter f) => f.apply(entries, now: now).map((e) => e.message).toList();

  group('LogFilter', () {
    test('no filter keeps everything in order', () {
      expect(const LogFilter().isActive, isFalse);
      expect(messages(const LogFilter()), entries.map((e) => e.message).toList());
    });

    test('category chip', () {
      expect(messages(const LogFilter(category: 'Geofence')), ['ENTER geofence', 'EXIT geofence']);
      expect(messages(const LogFilter(category: 'Car')), ['Car Bluetooth connected']);
    });

    test('time periods', () {
      expect(messages(const LogFilter(period: LogPeriod.hour)).length, 2);
      expect(messages(const LogFilter(period: LogPeriod.today)).length, 3); // since midnight
      expect(messages(const LogFilter(period: LogPeriod.day)).length, 4);
      expect(messages(const LogFilter(period: LogPeriod.week)).length, 5);
    });

    test('search matches every word, any case, in message or category', () {
      expect(messages(const LogFilter(query: 'geofence')), ['ENTER geofence', 'EXIT geofence']);
      expect(messages(const LogFilter(query: 'ENTER   Geofence')), ['ENTER geofence']);
      expect(messages(const LogFilter(query: 'error')), ['Gate call not placed: SIM missing']);
      expect(messages(const LogFilter(query: 'nothing like this')), isEmpty);
    });

    test('filters combine', () {
      final f = const LogFilter(category: 'Geofence', period: LogPeriod.hour, query: 'enter');
      expect(f.isActive, isTrue);
      expect(messages(f), ['ENTER geofence']);
    });
  });

  group('LogExport', () {
    test('file name carries the export time', () {
      expect(LogExport.fileName(DateTime(2026, 1, 2, 3, 4, 5)), 'gatekeeper-log-20260102-030405.txt');
    });

    test('text lists events oldest first with full date and the filter used', () {
      final filter = const LogFilter(category: 'Geofence', query: 'geofence');
      final text = LogExport.format(filter.apply(entries, now: now), filter: filter, now: now);
      final lines = text.trimRight().split('\n');
      expect(lines[0], 'GateKeeper activity log');
      expect(lines[1], 'Exported 2026-12-14 21:45:00');
      expect(lines[2], 'Filter: Geofence, "geofence"');
      expect(lines[3], '2 events');
      expect(lines[5], startsWith('2026-12-13 22:45:00  GEOFENCE'));
      expect(lines[5], endsWith('EXIT geofence'));
      expect(lines[6], endsWith('ENTER geofence'));
    });

    test('no filter is reported as none', () {
      final text = LogExport.format(entries, filter: const LogFilter(), now: now);
      expect(text, contains('Filter: none'));
      expect(text, contains('6 events'));
    });
  });

  group('LogsScreen', () {
    Future<FakePlatform> pump(WidgetTester tester) async {
      final platform = FakePlatform()
        ..logs = [
          LogEntryMessage(timestamp: DateTime.now().millisecondsSinceEpoch, category: 'CALL', message: 'Placing gate call'),
          LogEntryMessage(timestamp: DateTime.now().millisecondsSinceEpoch, category: 'GEOFENCE', message: 'ENTER geofence'),
        ];
      await tester.pumpWidget(MaterialApp(home: LogsScreen(controller: AppController(platform))));
      await tester.pumpAndSettle();
      return platform;
    }

    testWidgets('search narrows the list and can be reset', (tester) async {
      await pump(tester);
      expect(find.text('Placing gate call'), findsOneWidget);
      expect(find.text('ENTER geofence'), findsOneWidget);

      await tester.enterText(find.byType(TextField), 'enter');
      await tester.pump();
      expect(find.text('Placing gate call'), findsNothing);
      expect(find.text('ENTER geofence'), findsOneWidget);
      expect(find.text('1 of 2 events'), findsOneWidget);

      await tester.enterText(find.byType(TextField), 'zzz');
      await tester.pump();
      expect(find.text('No events match the filter'), findsOneWidget);

      await tester.tap(find.text('Reset filter'));
      await tester.pump();
      expect(find.text('Placing gate call'), findsOneWidget);
      expect(find.text('ENTER geofence'), findsOneWidget);
    });

    testWidgets('time period menu filters by age', (tester) async {
      final platform = FakePlatform()
        ..logs = [
          LogEntryMessage(timestamp: DateTime.now().millisecondsSinceEpoch, category: 'CALL', message: 'Recent call'),
          LogEntryMessage(
            timestamp: DateTime.now().subtract(const Duration(days: 2)).millisecondsSinceEpoch,
            category: 'CALL',
            message: 'Old call',
          ),
        ];
      await tester.pumpWidget(MaterialApp(home: LogsScreen(controller: AppController(platform))));
      await tester.pumpAndSettle();

      await tester.tap(find.byTooltip('Time period'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Last 24 hours'));
      await tester.pumpAndSettle();
      expect(find.text('Recent call'), findsOneWidget);
      expect(find.text('Old call'), findsNothing);
    });

    testWidgets('export shares only the filtered events', (tester) async {
      final platform = await pump(tester);
      await tester.tap(find.text('Calls'));
      await tester.pump();
      await tester.tap(find.byTooltip('Export log'));
      await tester.pumpAndSettle();

      expect(platform.shared, hasLength(1));
      final export = platform.shared.single;
      expect(export.fileName, startsWith('gatekeeper-log-'));
      expect(export.content, contains('Placing gate call'));
      expect(export.content, isNot(contains('ENTER geofence')));
      expect(export.content, contains('Filter: Calls'));
    });

    testWidgets('export with nothing to show says so', (tester) async {
      final platform = await pump(tester);
      await tester.enterText(find.byType(TextField), 'zzz');
      await tester.pump();
      await tester.tap(find.byTooltip('Export log'));
      await tester.pump();
      expect(platform.shared, isEmpty);
      expect(find.text('Nothing to export'), findsOneWidget);
    });
  });
}
