import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/plugins/app.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

const _prefsKey = 'flclash_home_auto_switch_v1';

class HomeAutoSwitchConfig {
  final bool enabled;
  final String probeUrl;
  final String groupName;
  final String homeProxy;
  final String awayProxy;
  final int timeoutMs;
  final bool autoDisableBypassPrivate;

  const HomeAutoSwitchConfig({
    this.enabled = true,
    this.probeUrl = 'http://192.168.50.1/luci-static/resources/cbi/help.gif',
    this.groupName = '家庭直连',
    this.homeProxy = 'DIRECT',
    this.awayProxy = 'wg-home',
    this.timeoutMs = 1500,
    this.autoDisableBypassPrivate = true,
  });

  HomeAutoSwitchConfig copyWith({
    bool? enabled,
    String? probeUrl,
    String? groupName,
    String? homeProxy,
    String? awayProxy,
    int? timeoutMs,
    bool? autoDisableBypassPrivate,
  }) {
    return HomeAutoSwitchConfig(
      enabled: enabled ?? this.enabled,
      probeUrl: probeUrl ?? this.probeUrl,
      groupName: groupName ?? this.groupName,
      homeProxy: homeProxy ?? this.homeProxy,
      awayProxy: awayProxy ?? this.awayProxy,
      timeoutMs: timeoutMs ?? this.timeoutMs,
      autoDisableBypassPrivate:
          autoDisableBypassPrivate ?? this.autoDisableBypassPrivate,
    );
  }

  Map<String, Object?> toJson() => {
    'enabled': enabled,
    'probeUrl': probeUrl,
    'groupName': groupName,
    'homeProxy': homeProxy,
    'awayProxy': awayProxy,
    'timeoutMs': timeoutMs,
    'autoDisableBypassPrivate': autoDisableBypassPrivate,
  };

  factory HomeAutoSwitchConfig.fromJson(Map<String, dynamic> json) {
    return HomeAutoSwitchConfig(
      enabled: json['enabled'] as bool? ?? true,
      probeUrl:
          (json['probeUrl'] as String?)?.trim().isNotEmpty == true
              ? (json['probeUrl'] as String).trim()
              : 'http://192.168.50.1/luci-static/resources/cbi/help.gif',
      groupName:
          (json['groupName'] as String?)?.trim().isNotEmpty == true
              ? (json['groupName'] as String).trim()
              : '家庭直连',
      homeProxy:
          (json['homeProxy'] as String?)?.trim().isNotEmpty == true
              ? (json['homeProxy'] as String).trim()
              : 'DIRECT',
      awayProxy:
          (json['awayProxy'] as String?)?.trim().isNotEmpty == true
              ? (json['awayProxy'] as String).trim()
              : 'wg-home',
      timeoutMs: (json['timeoutMs'] as num?)?.toInt() ?? 1500,
      autoDisableBypassPrivate:
          json['autoDisableBypassPrivate'] as bool? ?? true,
    );
  }
}

class HomeAutoSwitchStatus {
  final bool probing;
  final bool? isHome;
  final bool? hasWifi;
  final int statusCode;
  final int elapsedMs;
  final String reason;
  final String? activeProxy;
  final DateTime? updatedAt;
  final bool nativeManaged;

  const HomeAutoSwitchStatus({
    this.probing = false,
    this.isHome,
    this.hasWifi,
    this.statusCode = 0,
    this.elapsedMs = 0,
    this.reason = '尚未探测',
    this.activeProxy,
    this.updatedAt,
    this.nativeManaged = false,
  });

  HomeAutoSwitchStatus copyWith({
    bool? probing,
    bool? isHome,
    bool? hasWifi,
    int? statusCode,
    int? elapsedMs,
    String? reason,
    String? activeProxy,
    DateTime? updatedAt,
    bool? nativeManaged,
  }) {
    return HomeAutoSwitchStatus(
      probing: probing ?? this.probing,
      isHome: isHome ?? this.isHome,
      hasWifi: hasWifi ?? this.hasWifi,
      statusCode: statusCode ?? this.statusCode,
      elapsedMs: elapsedMs ?? this.elapsedMs,
      reason: reason ?? this.reason,
      activeProxy: activeProxy ?? this.activeProxy,
      updatedAt: updatedAt ?? this.updatedAt,
      nativeManaged: nativeManaged ?? this.nativeManaged,
    );
  }
}

class HomeAutoSwitchController extends ChangeNotifier {
  HomeAutoSwitchConfig _config = const HomeAutoSwitchConfig();
  HomeAutoSwitchStatus _status = const HomeAutoSwitchStatus();
  bool _initialized = false;
  int _seq = 0;
  WidgetRef? _attachedRef;

  HomeAutoSwitchConfig get config => _config;
  HomeAutoSwitchStatus get status => _status;

  void attachRef(WidgetRef ref) {
    _attachedRef = ref;
  }

  void detachRef(WidgetRef ref) {
    if (identical(_attachedRef, ref)) {
      _attachedRef = null;
    }
  }

  Future<void> init() async {
    if (_initialized) return;
    _initialized = true;
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_prefsKey);
      if (raw != null && raw.isNotEmpty) {
        final decoded = jsonDecode(raw);
        if (decoded is Map<String, dynamic>) {
          _config = HomeAutoSwitchConfig.fromJson(decoded);
          notifyListeners();
        }
      }
    } catch (error) {
      commonPrint.log(
        'HomeAutoSwitch init failed: $error',
        logLevel: LogLevel.warning,
      );
    }

    if (system.isAndroid && app != null) {
      app!.onHomeAutoStatusChanged = _applyNativeStatus;
      try {
        await app!.syncHomeAutoConfig(_config.toJson(), triggerNow: false);
        final nativeStatus = await app!.getHomeAutoStatus();
        if (nativeStatus.isNotEmpty) {
          _applyNativeStatus(nativeStatus);
        }
      } catch (error) {
        commonPrint.log(
          'HomeAutoSwitch native sync failed: $error',
          logLevel: LogLevel.warning,
        );
      }
    }
  }

  Future<void> updateConfig(
    HomeAutoSwitchConfig next, {
    WidgetRef? ref,
    bool triggerNow = false,
  }) async {
    _config = next;
    notifyListeners();
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString(_prefsKey, jsonEncode(next.toJson()));
    } catch (error) {
      commonPrint.log(
        'HomeAutoSwitch save failed: $error',
        logLevel: LogLevel.warning,
      );
    }
    if (system.isAndroid && app != null) {
      try {
        await app!.syncHomeAutoConfig(next.toJson(), triggerNow: triggerNow);
      } catch (error) {
        commonPrint.log(
          'HomeAutoSwitch native config sync failed: $error',
          logLevel: LogLevel.warning,
        );
      }
      if (ref != null && triggerNow) {
        unawaited(trigger(ref, force: true, triggerSource: 'config_update'));
      }
      return;
    }
    if (ref != null && triggerNow) {
      unawaited(trigger(ref, force: true, triggerSource: 'config_update'));
    }
  }

  Future<void> resetConfig({WidgetRef? ref}) async {
    await updateConfig(
      const HomeAutoSwitchConfig(),
      ref: ref,
      triggerNow: true,
    );
  }

  void _applyNativeStatus(Map<String, Object?> data) {
    if (data.isEmpty) return;
    final probing = data['probing'] == true;
    final isHome = data['isHome'] is bool ? data['isHome'] as bool : null;
    final hasWifi = data['hasWifi'] is bool ? data['hasWifi'] as bool : null;
    final statusCode = (data['statusCode'] as num?)?.toInt() ?? 0;
    final elapsedMs = (data['elapsedMs'] as num?)?.toInt() ?? 0;
    final reason = (data['reason'] as String?) ?? '';
    final activeProxy = data['activeProxy'] as String?;
    final groupName = (data['groupName'] as String?) ?? _config.groupName;
    final updatedAtMs = (data['updatedAtMs'] as num?)?.toInt() ?? 0;
    final nativeManaged = data['nativeManaged'] == true;

    _status = HomeAutoSwitchStatus(
      probing: probing,
      isHome: isHome,
      hasWifi: hasWifi,
      statusCode: statusCode,
      elapsedMs: elapsedMs,
      reason: reason.isNotEmpty ? reason : _status.reason,
      activeProxy: activeProxy,
      updatedAt:
          updatedAtMs > 0
              ? DateTime.fromMillisecondsSinceEpoch(updatedAtMs)
              : DateTime.now(),
      nativeManaged: nativeManaged,
    );
    notifyListeners();

    final ref = _attachedRef;
    if (!probing &&
        ref != null &&
        activeProxy != null &&
        activeProxy.isNotEmpty) {
      try {
        final currentProfile = ref.read(currentProfileProvider);
        if (currentProfile != null &&
            currentProfile.selectedMap[groupName] != activeProxy) {
          ref
              .read(profilesActionProvider.notifier)
              .updateCurrentSelectedMap(groupName, activeProxy);
          ref.read(proxiesActionProvider.notifier).updateGroupsDebounce();
        }
      } catch (error) {
        commonPrint.log(
          'HomeAutoSwitch UI sync skipped: $error',
          logLevel: LogLevel.warning,
        );
      }
    }
  }

  Future<void> trigger(
    WidgetRef ref, {
    bool force = false,
    String triggerSource = 'network',
  }) async {
    _attachedRef = ref;
    await init();
    final cfg = _config;
    if (!cfg.enabled) return;

    if (cfg.autoDisableBypassPrivate &&
        system.isAndroid &&
        ref.read(networkSettingProvider).bypassPrivateRoute) {
      ref
          .read(networkSettingProvider.notifier)
          .update((state) => state.copyWith(bypassPrivateRoute: false));
    }

    // On Android, delegate directly to the native service-layer engine so
    // background / screen-off / recents-swiped / tile-started runs share one
    // authoritative switcher with zero duplicate probes.
    if (system.isAndroid && app != null) {
      final seq = ++_seq;
      _status = _status.copyWith(probing: true, nativeManaged: true);
      notifyListeners();
      try {
        await app!.syncHomeAutoConfig(cfg.toJson(), triggerNow: false);
        final res = await app!.triggerHomeAutoSwitch(
          source: triggerSource,
          force: force,
        );
        if (seq != _seq) return;
        _applyNativeStatus(res);
      } catch (error) {
        if (seq != _seq) return;
        commonPrint.log(
          'HomeAutoSwitch native trigger failed: $error',
          logLevel: LogLevel.warning,
        );
        _status = _status.copyWith(
          probing: false,
          reason: 'native_error: $error',
          updatedAt: DateTime.now(),
        );
        notifyListeners();
      }
      return;
    }

    final groups = ref.read(groupsProvider);
    final group = groups.getGroup(cfg.groupName);
    if (group == null) {
      _status = HomeAutoSwitchStatus(
        probing: false,
        reason: '当前订阅无「${cfg.groupName}」策略组',
        updatedAt: DateTime.now(),
      );
      notifyListeners();
      return;
    }

    final seq = ++_seq;
    _status = _status.copyWith(probing: true);
    notifyListeners();

    final probe = await _probeDesktop(cfg.probeUrl, cfg.timeoutMs);
    if (seq != _seq) return;

    final isHome = probe['isHome'] == true;
    final hasWifi = probe['hasWifi'] as bool?;
    final statusCode = (probe['statusCode'] as num?)?.toInt() ?? 0;
    final elapsedMs = (probe['elapsedMs'] as num?)?.toInt() ?? 0;
    final reason = (probe['reason'] as String?) ?? '';

    final desired = isHome ? cfg.homeProxy : cfg.awayProxy;
    final hasDesired = group.all.any((proxy) => proxy.name == desired);
    if (!hasDesired) {
      _status = HomeAutoSwitchStatus(
        probing: false,
        isHome: isHome,
        hasWifi: hasWifi,
        statusCode: statusCode,
        elapsedMs: elapsedMs,
        reason: '策略组缺少节点「$desired」($reason)',
        updatedAt: DateTime.now(),
      );
      notifyListeners();
      return;
    }

    final selectedMap =
        ref.read(currentProfileProvider)?.selectedMap ??
        const <String, String>{};
    final current = group.getCurrentSelectedName(
      selectedMap[cfg.groupName] ?? '',
    );

    if (force || current != desired) {
      commonPrint.log(
        'HomeAutoSwitch[$triggerSource]: isHome=$isHome ($reason, ${elapsedMs}ms) -> ${cfg.groupName}: $current => $desired',
        logLevel: LogLevel.info,
      );
      await ref
          .read(proxiesActionProvider.notifier)
          .changeProxy(groupName: cfg.groupName, proxyName: desired);
      ref.read(proxiesActionProvider.notifier).updateGroupsDebounce();
    } else {
      commonPrint.log(
        'HomeAutoSwitch[$triggerSource]: keep ${cfg.groupName}=$desired (isHome=$isHome, ${elapsedMs}ms)',
        logLevel: LogLevel.info,
      );
    }

    _status = HomeAutoSwitchStatus(
      probing: false,
      isHome: isHome,
      hasWifi: hasWifi,
      statusCode: statusCode,
      elapsedMs: elapsedMs,
      reason: reason,
      activeProxy: desired,
      updatedAt: DateTime.now(),
    );
    notifyListeners();
  }

  Future<Map<String, Object?>> _probeDesktop(String url, int timeoutMs) async {
    final stopwatch = Stopwatch()..start();
    final client =
        HttpClient()
          ..connectionTimeout = Duration(milliseconds: timeoutMs)
          ..findProxy = (_) => 'DIRECT';
    try {
      final req = await client
          .getUrl(Uri.parse(url))
          .timeout(Duration(milliseconds: timeoutMs));
      req.followRedirects = false;
      final res = await req.close().timeout(Duration(milliseconds: timeoutMs));
      await res.drain<void>();
      final code = res.statusCode;
      final isHome = code >= 200 && code < 300;
      return {
        'isHome': isHome,
        'hasWifi': true,
        'statusCode': code,
        'elapsedMs': stopwatch.elapsedMilliseconds,
        'reason': isHome ? 'http_$code' : 'unexpected_http_$code',
      };
    } catch (error) {
      return {
        'isHome': false,
        'hasWifi': true,
        'statusCode': 0,
        'elapsedMs': stopwatch.elapsedMilliseconds,
        'reason': error.toString(),
      };
    } finally {
      client.close(force: true);
    }
  }
}

final homeAutoSwitchController = HomeAutoSwitchController();
