import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../app_controller.dart';
import '../../platform/gatekeeper_platform.dart';
import '../../ui/labels.dart';
import 'log_filter.dart';

class LogsScreen extends StatefulWidget {
  const LogsScreen({super.key, required this.controller});

  final AppController controller;

  @override
  State<LogsScreen> createState() => _LogsScreenState();
}

class _LogsScreenState extends State<LogsScreen> {
  /// The device keeps at most 1200 lines, so this loads everything there is to filter and export.
  static const _loadLimit = 1200;

  final _search = TextEditingController();
  List<LogEntryMessage> _entries = const [];
  LogFilter _filter = const LogFilter();
  bool _exporting = false;

  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_load);
    _load();
  }

  @override
  void dispose() {
    widget.controller.removeListener(_load);
    _search.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    final entries = await widget.controller.platform.getLogs(_loadLimit);
    if (mounted) setState(() => _entries = entries);
  }

  Future<void> _clear() async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Clear the activity log?'),
        content: const Text('All log entries on this device are deleted. This cannot be undone.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('Clear')),
        ],
      ),
    );
    if (ok != true) return;
    await widget.controller.platform.clearLogs();
    await _load();
  }

  Future<void> _export(List<LogEntryMessage> visible) async {
    final messenger = ScaffoldMessenger.of(context);
    if (visible.isEmpty) {
      messenger.showSnackBar(const SnackBar(content: Text('Nothing to export')));
      return;
    }
    setState(() => _exporting = true);
    final now = DateTime.now();
    try {
      await widget.controller.platform.shareLogs(
        LogExport.fileName(now),
        LogExport.format(visible, filter: _filter, now: now),
      );
    } on PlatformException catch (e) {
      messenger.showSnackBar(SnackBar(content: Text('Export failed: ${e.message ?? e.code}')));
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  void _resetFilter() {
    _search.clear();
    setState(() => _filter = const LogFilter());
  }

  IconData _icon(String category) => switch (category) {
    'GEOFENCE' => Icons.place_outlined,
    'VEHICLE' => Icons.directions_car_outlined,
    'ANDROID_AUTO' => Icons.phone_android_outlined,
    'BLUETOOTH' => Icons.bluetooth,
    'LOCATION' => Icons.my_location_outlined,
    'TRIGGER' => Icons.bolt_outlined,
    'CALL' => Icons.call_outlined,
    'ERROR' => Icons.error_outline,
    'TEST' => Icons.science_outlined,
    _ => Icons.info_outline,
  };

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final visible = _filter.apply(_entries);
    return Scaffold(
      appBar: AppBar(
        title: const Text('Activity log'),
        actions: [
          PopupMenuButton<LogPeriod>(
            tooltip: 'Time period',
            icon: Icon(
              Icons.schedule,
              color: _filter.period == LogPeriod.all ? null : scheme.primary,
            ),
            initialValue: _filter.period,
            onSelected: (p) => setState(() => _filter = _filter.copyWith(period: p)),
            itemBuilder: (_) => [
              for (final p in LogPeriod.values) CheckedPopupMenuItem(value: p, checked: _filter.period == p, child: Text(p.label)),
            ],
          ),
          IconButton(
            tooltip: 'Export log',
            onPressed: _exporting ? null : () => _export(visible),
            icon: const Icon(Icons.ios_share),
          ),
          IconButton(tooltip: 'Clear log', onPressed: _clear, icon: const Icon(Icons.delete_sweep_outlined)),
        ],
      ),
      body: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(12, 8, 12, 0),
            child: TextField(
              controller: _search,
              textInputAction: TextInputAction.search,
              decoration: InputDecoration(
                isDense: true,
                hintText: 'Search the log',
                prefixIcon: const Icon(Icons.search),
                border: const OutlineInputBorder(),
                suffixIcon: _filter.query.isEmpty
                    ? null
                    : IconButton(
                        tooltip: 'Clear search',
                        icon: const Icon(Icons.close),
                        onPressed: () {
                          _search.clear();
                          setState(() => _filter = _filter.copyWith(query: ''));
                        },
                      ),
              ),
              onChanged: (q) => setState(() => _filter = _filter.copyWith(query: q)),
            ),
          ),
          SizedBox(
            height: 52,
            child: ListView(
              scrollDirection: Axis.horizontal,
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
              children: [
                for (final f in logCategoryFilters.keys)
                  Padding(
                    padding: const EdgeInsets.only(right: 8),
                    child: FilterChip(
                      label: Text(f),
                      selected: _filter.category == f,
                      onSelected: (_) => setState(() => _filter = _filter.copyWith(category: f)),
                    ),
                  ),
              ],
            ),
          ),
          if (_filter.isActive)
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 0, 8, 0),
              child: Row(
                children: [
                  Expanded(
                    child: Text(
                      [
                        '${visible.length} of ${_entries.length} events',
                        if (_filter.period != LogPeriod.all) _filter.period.label.toLowerCase(),
                      ].join(' · '),
                      style: Theme.of(context).textTheme.bodySmall?.copyWith(color: scheme.onSurfaceVariant),
                    ),
                  ),
                  TextButton(onPressed: _resetFilter, child: const Text('Reset filter')),
                ],
              ),
            ),
          Expanded(
            child: RefreshIndicator(
              onRefresh: _load,
              child: visible.isEmpty
                  ? ListView(
                      children: [
                        const SizedBox(height: 120),
                        Center(child: Text(_entries.isEmpty ? 'No events yet' : 'No events match the filter')),
                      ],
                    )
                  : ListView.separated(
                      itemCount: visible.length,
                      separatorBuilder: (_, _) => const Divider(height: 1, indent: 56),
                      itemBuilder: (context, i) {
                        final e = visible[i];
                        final isError = e.category == 'ERROR';
                        return ListTile(
                          dense: true,
                          leading: Icon(_icon(e.category), color: isError ? scheme.error : scheme.onSurfaceVariant),
                          title: Text(e.message),
                          subtitle: Text(
                            '${Labels.time(e.timestamp)} · ${e.category.toLowerCase().replaceAll('_', ' ')}',
                          ),
                        );
                      },
                    ),
            ),
          ),
        ],
      ),
    );
  }
}
