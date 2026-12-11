import 'dart:async';

import 'package:flutter/material.dart';

import 'services/device_control_bridge.dart';

/// "Hands-free mode" setup card. Drop it into ChooseControls:
///   HandsFreeCard(bridge: DeviceControlBridge())
/// It re-checks the status when the app comes back to the foreground.
class HandsFreeCard extends StatefulWidget {
  final DeviceControlBridge bridge;

  const HandsFreeCard({super.key, required this.bridge});

  @override
  State<HandsFreeCard> createState() => _HandsFreeCardState();
}

class _HandsFreeCardState extends State<HandsFreeCard>
    with WidgetsBindingObserver {
  String _status = '';

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(_refresh());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_refresh());
  }

  Future<void> _refresh() async {
    try {
      final s = await widget.bridge.handsFreeStatus();
      if (mounted) setState(() => _status = s);
    } catch (_) {}
  }

  Future<void> _setup() async {
    try {
      await widget.bridge.handsFreeSetup();
    } catch (_) {}
    await Future<void>.delayed(const Duration(seconds: 1));
    await _refresh();
  }

  @override
  Widget build(BuildContext context) {
    final ready = _status == 'READY';

    final (title, body, button) = switch (_status) {
      'READY' => (
        'Hands-free mode is on',
        'Wi-Fi, Bluetooth, mobile data, Airplane mode and Location now work '
            'with the phone locked and the screen off.',
        null,
      ),
      'NEEDS_PERMISSION' => (
        'Allow Hello Boss in Shizuku',
        'Shizuku is running. Tap Allow when it asks.',
        'Allow',
      ),
      'NOT_RUNNING' => (
        'Start Shizuku',
        'Open Shizuku and tap "Start via Wireless debugging". Do this again '
            'after every restart of the phone.',
        'Open Shizuku',
      ),
      _ => (
        'Hands-free mode (optional)',
        'Android does not let apps switch Wi-Fi, Bluetooth, mobile data, '
            'Airplane mode or Location while the phone is locked. Install the '
            'free Shizuku app to allow it.',
        'Get Shizuku',
      ),
    };

    return Card(
      margin: const EdgeInsets.symmetric(vertical: 8),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(ready ? Icons.check_circle : Icons.lock_open),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    title,
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Text(body),
            if (button != null) ...[
              const SizedBox(height: 12),
              FilledButton(onPressed: _setup, child: Text(button)),
            ],
          ],
        ),
      ),
    );
  }
}
