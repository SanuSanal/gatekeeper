import '../../platform/gatekeeper_platform.dart';

/// How far back the activity log shows events.
enum LogPeriod {
  all('Any time'),
  hour('Last hour'),
  today('Today'),
  day('Last 24 hours'),
  week('Last 7 days');

  const LogPeriod(this.label);

  final String label;

  /// Earliest timestamp (epoch ms) this period includes, or null for no limit.
  int? since(DateTime now) => switch (this) {
        LogPeriod.all => null,
        LogPeriod.hour => now.subtract(const Duration(hours: 1)).millisecondsSinceEpoch,
        LogPeriod.today => DateTime(now.year, now.month, now.day).millisecondsSinceEpoch,
        LogPeriod.day => now.subtract(const Duration(hours: 24)).millisecondsSinceEpoch,
        LogPeriod.week => now.subtract(const Duration(days: 7)).millisecondsSinceEpoch,
      };
}

/// Category chips of the activity log. null means every category.
const Map<String, Set<String>?> logCategoryFilters = {
  'All': null,
  'Geofence': {'GEOFENCE'},
  'Vehicle': {'VEHICLE'},
  'Car': {'BLUETOOTH', 'LOCATION', 'ANDROID_AUTO'},
  'Triggers': {'TRIGGER'},
  'Calls': {'CALL'},
  'Errors': {'ERROR'},
  'System': {'SYSTEM', 'TEST'},
};

/// The activity log's filter: a category chip, a time period and free text, all combined.
class LogFilter {
  const LogFilter({this.category = 'All', this.period = LogPeriod.all, this.query = ''});

  final String category;
  final LogPeriod period;
  final String query;

  bool get isActive => category != 'All' || period != LogPeriod.all || query.trim().isNotEmpty;

  LogFilter copyWith({String? category, LogPeriod? period, String? query}) => LogFilter(
        category: category ?? this.category,
        period: period ?? this.period,
        query: query ?? this.query,
      );

  List<LogEntryMessage> apply(List<LogEntryMessage> entries, {DateTime? now}) {
    final allowed = logCategoryFilters[category];
    final since = period.since(now ?? DateTime.now());
    final words = query.toLowerCase().split(RegExp(r'\s+')).where((w) => w.isNotEmpty).toList();
    return entries.where((e) {
      if (allowed != null && !allowed.contains(e.category)) return false;
      if (since != null && e.timestamp < since) return false;
      if (words.isEmpty) return true;
      final text = '${e.message} ${e.category}'.toLowerCase();
      return words.every(text.contains);
    }).toList();
  }
}

/// Plain-text export of log entries, oldest first, with full local date and time.
class LogExport {
  static String fileName(DateTime now) =>
      'gatekeeper-log-${now.year}${_two(now.month)}${_two(now.day)}-${_two(now.hour)}${_two(now.minute)}${_two(now.second)}.txt';

  static String format(List<LogEntryMessage> newestFirst, {required LogFilter filter, required DateTime now}) {
    final b = StringBuffer()
      ..writeln('GateKeeper activity log')
      ..writeln('Exported ${_stamp(now)}')
      ..writeln('Filter: ${_describe(filter)}')
      ..writeln('${newestFirst.length} ${newestFirst.length == 1 ? 'event' : 'events'}')
      ..writeln();
    for (final e in newestFirst.reversed) {
      b.writeln('${_stamp(DateTime.fromMillisecondsSinceEpoch(e.timestamp))}  ${e.category.padRight(12)}  ${e.message}');
    }
    return b.toString();
  }

  static String _describe(LogFilter f) {
    if (!f.isActive) return 'none';
    final parts = <String>[
      if (f.category != 'All') f.category,
      if (f.period != LogPeriod.all) f.period.label,
      if (f.query.trim().isNotEmpty) '"${f.query.trim()}"',
    ];
    return parts.join(', ');
  }

  static String _stamp(DateTime t) =>
      '${t.year}-${_two(t.month)}-${_two(t.day)} ${_two(t.hour)}:${_two(t.minute)}:${_two(t.second)}';

  static String _two(int v) => v.toString().padLeft(2, '0');
}
