package org.streamagent.domain.review;

import org.streamagent.domain.access.ApiProblem;
import org.streamagent.infrastructure.resources.GitResourceProvider;

import java.util.*;

/** Operator diagnostics only; no exception messages, payloads, stderr or filesystem paths. */
final class ReviewFailureDetails {
    private static final Map<String, String> REASONS =
            Map.ofEntries(
                    Map.entry(
                            "REVIEW_EVIDENCE_BUDGET_EXCEEDED", "讨论等证据在移除文件补丁后仍超过50000字符，未截断或送交模型"),
                    Map.entry(
                            "REVIEW_FROZEN_SOURCE_NOT_PREPARABLE",
                            "事件不满足源码准备的来源、激活时间、导入或冻结快照一致性条件"),
                    Map.entry("REVIEW_RESOURCE_TOOLS_NOT_AUTHORIZED", "冻结能力未授权全部必需资源读取工具"),
                    Map.entry("REVIEW_SOURCE_SCOPE_DENIED", "仓库或冻结源码配置与当前授权作用域不一致"),
                    Map.entry(
                            "REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE",
                            "原源码源未启用或其类型、位置、身份配置不匹配"),
                    Map.entry("REVIEW_SOURCE_COMMAND_FAILED", "源码缓存维护命令执行失败，原始命令输出未记录"),
                    Map.entry("REVIEW_SOURCE_FETCH_TIMEOUT", "固定提交的源码准备超过时间限制"),
                    Map.entry("REVIEW_SOURCE_OBJECTS_INCOMPLETE", "固定提交所需本地Git对象不完整"),
                    Map.entry("REVIEW_SOURCE_CLEANUP_UNCONFIRMED", "源码进程清理未获证实，隔离标记与缓存锁保留，需运维核验"),
                    Map.entry("REVIEW_SOURCE_CACHE_BUSY", "源码缓存已有维护者持锁，本次无法取得锁"),
                    Map.entry("REVIEW_PINNED_RESOURCE_REQUIRED", "大证据缺少可用的固定版本源码源"),
                    Map.entry(
                            "REVIEW_CONTEXT_BUDGET_EXCEEDED",
                            "完整必需证据封装与冻结提示、协议、身份及请求合计超过现有上下文字符限制"),
                    Map.entry("IDEMPOTENCY_CONFLICT", "同一幂等标识已有不同请求指纹，拒绝重复执行"),
                    Map.entry("RESOURCE_COMPARISON_TOO_LARGE", "固定版本差异超过比较大小限制"),
                    Map.entry("CONTEXT_STORAGE_LIMITED", "证据存储容量或配额不足"));
    private static final Map<String, String> FIXED_MESSAGES =
            Map.ofEntries(
                    Map.entry("resource cache unavailable", "本地源码缓存目录或Git结构不存在"),
                    Map.entry("resource tree budget exceeded", "源码文件树超过20000条目上限"),
                    Map.entry("resource is not UTF-8 text", "资源字节无法按UTF-8解码"),
                    Map.entry("resource version is not a commit", "固定资源版本不是可读取的Git提交"),
                    Map.entry("full immutable resource version required", "资源版本不是完整不可变提交ID"),
                    Map.entry("invalid resource path", "资源路径不符合安全读取规则"),
                    Map.entry(
                            "resource content unavailable or over budget",
                            "旧资源读取器将命令失败与输出超限合并，无法从此异常区分"),
                    Map.entry("resource read timed out", "本地Git资源读取超过8秒限制"),
                    Map.entry("resource reader busy", "本地资源读取并发槽在期限内不可用"),
                    Map.entry("resource read unavailable", "启动、等待或读取本地Git子进程失败"));

    static String describe(Throwable error) {
        String reason = "未分类异常，已记录受限代码位置；原始异常文本未采集";
        if (error instanceof ApiProblem p)
            reason = REASONS.getOrDefault(p.code, "业务校验拒绝；该错误尚未配置固定原因说明");
        else if (error.getMessage() != null && FIXED_MESSAGES.containsKey(error.getMessage()))
            reason = FIXED_MESSAGES.get(error.getMessage());
        String metrics = "";
        if (error instanceof GitResourceProvider.ReadFailure r) {
            reason = r.overBudget ? "本地Git输出超过字节上限，证据准备已停止" : "本地Git命令非零退出，证据准备已停止";
            metrics =
                    " observed_bytes_at_least="
                            + r.observedBytesAtLeast
                            + " byte_limit="
                            + r.byteLimit
                            + " exit_code="
                            + r.exitCode;
        }
        var locations = new ArrayList<String>();
        for (StackTraceElement f : error.getStackTrace()) {
            if (f.getClassName().startsWith("org.streamagent.")
                    && f.getClassName().matches("[A-Za-z0-9_.$]+")
                    && f.getMethodName().matches("[A-Za-z0-9_$<>]+"))
                locations.add(f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber());
            if (locations.size() == 5) break;
        }
        var types = new ArrayList<String>();
        Throwable cause = error;
        for (int i = 0; i < 4 && cause != null; i++, cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            types.add(name.matches("[A-Za-z0-9_$]{1,100}") ? name : "OTHER_EXCEPTION");
        }
        return "reason="
                + reason
                + metrics
                + " cause_types="
                + String.join(">", types)
                + " locations="
                + String.join(",", locations);
    }
}
