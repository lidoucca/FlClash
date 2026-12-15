import 'dart:async';

import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/common/home_auto_switch.dart';
import 'package:fl_clash/ui/icons/icons.dart';
import 'package:fl_clash/widgets/widgets.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

class HomeAutoSwitchView extends ConsumerStatefulWidget {
  const HomeAutoSwitchView({super.key});

  @override
  ConsumerState<HomeAutoSwitchView> createState() => _HomeAutoSwitchViewState();
}

class _HomeAutoSwitchViewState extends ConsumerState<HomeAutoSwitchView> {
  @override
  void initState() {
    super.initState();
    unawaited(homeAutoSwitchController.init());
  }

  String _formatStatusSubtitle(HomeAutoSwitchStatus status) {
    if (status.probing) return '正在通过物理 Wi-Fi 探测家庭网关...';
    final envLabel = switch (status.isHome) {
      true => '在家局域网',
      false => status.hasWifi == false ? '移动网络 / 无 Wi-Fi' : '外出 Wi-Fi',
      null => '等待探测',
    };
    final proxyLabel = status.activeProxy != null
        ? ' · 节点: ${status.activeProxy}'
        : '';
    final latency = status.elapsedMs > 0 ? ' · ${status.elapsedMs} ms' : '';
    final detail = status.reason.isNotEmpty ? ' (${status.reason})' : '';
    return '$envLabel$proxyLabel$latency$detail';
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: homeAutoSwitchController,
      builder: (context, _) {
        final cfg = homeAutoSwitchController.config;
        final st = homeAutoSwitchController.status;
        return BaseScaffold(
          title: '家庭网络自动切换',
          body: ListView(
            padding: context.listInsets.page().copyWith(
              top: context.sectionsTopPadding,
              bottom: 16 + context.bottomInset,
            ),
            children: [
              generateSection(
                title: '实时状态',
                items: [
                  ListItem(
                    leading: const GlyphIcon(AppGlyphs.exchanges),
                    title: Text(
                      st.isHome == true
                          ? '当前已识别：在家（直连）'
                          : st.isHome == false
                              ? '当前已识别：外出（隧道回家）'
                              : '等待首次网络探测',
                    ),
                    subtitle: Text(_formatStatusSubtitle(st)),
                  ),
                  ListItem(
                    leading: const GlyphIcon(AppGlyphs.refresh),
                    title: const Text('立即探测并切换'),
                    subtitle: const Text('直接经物理网卡探活，不经过 VPN、不需要定位权限'),
                    onTap: () {
                      unawaited(
                        homeAutoSwitchController.trigger(
                          ref,
                          force: true,
                          triggerSource: 'manual',
                        ),
                      );
                    },
                  ),
                ],
                footer:
                    '切网瞬间由系统物理 Wi-Fi 网卡直连探测路由器：纯 5G 零发包直接切隧道，家里 Wi-Fi 返回 200 秒切直连并自动清旧连接。',
              ),
              generateSection(
                title: '自动切换开关',
                items: [
                  ListItem.toggle(
                    title: const Text('启用切网自动切换'),
                    subtitle: const Text('Wi-Fi 与蜂窝切换、VPN 启动时自动触发'),
                    value: cfg.enabled,
                    onChanged: (value) {
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(enabled: value),
                          ref: ref,
                          triggerNow: value,
                        ),
                      );
                    },
                  ),
                  ListItem.toggle(
                    title: const Text('自动关闭“绕过私有路由地址”'),
                    subtitle: const Text('防止 5G 下访问家庭内网 IP 绕开隧道导致超时'),
                    value: cfg.autoDisableBypassPrivate,
                    onChanged: (value) {
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(autoDisableBypassPrivate: value),
                          ref: ref,
                          triggerNow: value,
                        ),
                      );
                    },
                  ),
                ],
              ),
              generateSection(
                title: '规则与目标配置',
                items: [
                  ListItem.input(
                    title: const Text('路由器探活地址'),
                    subtitle: Text(cfg.probeUrl),
                    dialogTitle: '路由器探活地址',
                    value: cfg.probeUrl,
                    onChanged: (value) {
                      final trimmed = value?.trim() ?? '';
                      if (trimmed.isEmpty) return;
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(probeUrl: trimmed),
                          ref: ref,
                          triggerNow: true,
                        ),
                      );
                    },
                  ),
                  ListItem.input(
                    title: const Text('目标策略组'),
                    subtitle: Text(cfg.groupName),
                    dialogTitle: '目标策略组',
                    value: cfg.groupName,
                    onChanged: (value) {
                      final trimmed = value?.trim() ?? '';
                      if (trimmed.isEmpty) return;
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(groupName: trimmed),
                          ref: ref,
                          triggerNow: true,
                        ),
                      );
                    },
                  ),
                  ListItem.input(
                    title: const Text('在家节点（探测 200）'),
                    subtitle: Text(cfg.homeProxy),
                    dialogTitle: '在家节点',
                    value: cfg.homeProxy,
                    onChanged: (value) {
                      final trimmed = value?.trim() ?? '';
                      if (trimmed.isEmpty) return;
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(homeProxy: trimmed),
                          ref: ref,
                          triggerNow: true,
                        ),
                      );
                    },
                  ),
                  ListItem.input(
                    title: const Text('出门节点（隧道）'),
                    subtitle: Text(cfg.awayProxy),
                    dialogTitle: '出门节点',
                    value: cfg.awayProxy,
                    onChanged: (value) {
                      final trimmed = value?.trim() ?? '';
                      if (trimmed.isEmpty) return;
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(awayProxy: trimmed),
                          ref: ref,
                          triggerNow: true,
                        ),
                      );
                    },
                  ),
                  ListItem.input(
                    title: const Text('探测超时（毫秒）'),
                    subtitle: Text('${cfg.timeoutMs} ms'),
                    dialogTitle: '探测超时（毫秒）',
                    value: '${cfg.timeoutMs}',
                    keyboardType: TextInputType.number,
                    onChanged: (value) {
                      final parsed = int.tryParse(value?.trim() ?? '');
                      if (parsed == null || parsed < 300 || parsed > 10000) {
                        return;
                      }
                      unawaited(
                        homeAutoSwitchController.updateConfig(
                          cfg.copyWith(timeoutMs: parsed),
                          ref: ref,
                        ),
                      );
                    },
                  ),
                ],
              ),
              generateSection(
                title: '维护',
                items: [
                  ListItem(
                    leading: const GlyphIcon(AppGlyphs.reset),
                    title: const Text('恢复默认配置'),
                    subtitle: const Text('重置为标准路由器探活与「家庭直连」策略组'),
                    onTap: () {
                      unawaited(homeAutoSwitchController.resetConfig(ref: ref));
                    },
                  ),
                ],
                last: true,
              ),
            ],
          ),
        );
      },
    );
  }
}
