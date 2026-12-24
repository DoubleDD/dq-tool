package com.example.dq.controller;

import com.example.dq.model.*;
import com.example.dq.service.ExportCenterService;
import com.example.dq.service.FieldAuditExcelParser;
import com.example.dq.service.FieldAuditExportService;
import com.example.dq.service.FieldAuditProfileService;
import com.example.dq.service.FieldAuditService;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import jakarta.servlet.http.HttpServletResponse;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 表分类复核与字段命名规范检查 REST 控制器(Javalin 薄壳,路由在 WebServer 注册)。
 */
public class FieldAuditController {

    private final FieldAuditService auditService;
    private final FieldAuditProfileService profileService;
    private final FieldAuditExportService exportService;
    private final ExportCenterService exportCenterService;

    public FieldAuditController(
            FieldAuditService auditService,
            FieldAuditProfileService profileService,
            FieldAuditExportService exportService,
            ExportCenterService exportCenterService) {
        this.auditService = auditService;
        this.profileService = profileService;
        this.exportService = exportService;
        this.exportCenterService = exportCenterService;
    }

    // ==================== 任务生命周期 ====================

    /** 上传双 Sheet Excel 创建审查任务(跳过「无价值」并按 IP 匹配现有数据源) */
    public void importExcel(Context ctx) throws Exception {
        UploadedFile file = ctx.uploadedFile("file");
        if (file == null) {
            throw new IllegalArgumentException("请选择要上传的 Excel 文件");
        }
        String filename = file.filename() == null ? "" : file.filename();
        if (!filename.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
            throw new IllegalArgumentException("仅支持 .xlsx 文件");
        }
        String pidStr = ctx.formParam("profileId");
        Long profileId = (pidStr == null || pidStr.isBlank()) ? null : Long.parseLong(pidStr.trim());
        try (var in = file.content()) {
            ctx.json(auditService.importExcel(filename, in, profileId));
        }
    }

    /** 手动选择数据源/库/schema/表创建审查任务(跳过分类复核,直接进入字段命名检查) */
    public void createManual(Context ctx) {
        FieldAuditManualRequest req = ctx.bodyAsClass(FieldAuditManualRequest.class);
        ctx.json(auditService.createManual(req));
    }

    /** 字段规范检查默认数据源设置(数据库IP为空的行按此数据源下指定库/schema 匹配) */
    public void getDefaultSource(Context ctx) {
        FieldAuditDefaultSourceView source = auditService.getDefaultSource();
        ctx.json(new FieldAuditDefaultSourceState(source != null, source));
    }

    public void saveDefaultSource(Context ctx) {
        FieldAuditDefaultSourceRequest req = ctx.bodyAsClass(FieldAuditDefaultSourceRequest.class);
        ctx.json(auditService.saveDefaultSource(req));
    }

    public void clearDefaultSource(Context ctx) {
        auditService.clearDefaultSource();
        ctx.json(Map.of("ok", true));
    }

    public void listJobs(Context ctx) {
        ctx.json(auditService.listJobs());
    }

    public void listActiveJobs(Context ctx) {
        ctx.json(auditService.listActiveJobs());
    }

    public void detail(Context ctx) {
        ctx.json(auditService.detail(id(ctx)));
    }

    public void rematch(Context ctx) {
        ctx.json(auditService.rematchDatasources(id(ctx)));
    }

    public void bindDatasources(Context ctx) {
        DatasourceBindingsRequest req = ctx.bodyAsClass(DatasourceBindingsRequest.class);
        ctx.json(auditService.bindDatasources(id(ctx), req));
    }

    public void start(Context ctx) {
        ctx.json(auditService.start(id(ctx)));
    }

    public void pause(Context ctx) {
        auditService.pause(id(ctx));
        ctx.json(Map.of("ok", true));
    }

    public void resume(Context ctx) {
        auditService.resume(id(ctx));
        ctx.json(Map.of("ok", true));
    }

    public void reevaluate(Context ctx) {
        String pidStr = ctx.queryParam("profileId");
        Long pid = (pidStr == null || pidStr.isBlank()) ? null : Long.parseLong(pidStr.trim());
        ctx.json(auditService.reevaluateWithLatestProfile(id(ctx), pid));
    }

    public void deleteBatch(Context ctx) {
        FieldAuditDeleteRequest req = ctx.bodyAsClass(FieldAuditDeleteRequest.class);
        ctx.json(auditService.deleteJobs(req.getIds()));
    }

    /** 下载标准双 Sheet 导入模版(业务数据价值分类 + 复核后分类) */
    public void template(Context ctx) throws Exception {
        String fileName = "字段规范检查导入模版.xlsx";
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeFilename(fileName));
        exportCenterService.recordStart(ExportKind.TEMPLATE, "字段规范检查导入模版", fileName, null, ExportTrace.fullPath(ctx));
        FieldAuditExcelParser.INSTANCE.writeTemplate(response.getOutputStream());
    }

    // ==================== 页面 1: 分类不准表清单 ====================

    public void queryCategoryIssues(Context ctx) {
        ctx.json(auditService.queryCategoryIssues(id(ctx), parseCategoryFilter(ctx)));
    }

    public void reviewCategory(Context ctx) {
        long jobId = id(ctx);
        long itemId = Long.parseLong(ctx.pathParam("itemId"));
        CategoryReviewRequest req = ctx.bodyAsClass(CategoryReviewRequest.class);
        ctx.json(auditService.reviewCategory(jobId, itemId, req));
    }

    /** 独立导出 Excel 1: 《复核后分类不准表清单.xlsx》(支持透传页面当前筛选条件) */
    public void exportCategoryIssues(Context ctx) throws Exception {
        long jobId = id(ctx);
        CategoryIssueFilter filter = parseCategoryFilter(ctx);
        String fileName = exportService.categoryIssuesFileName(jobId);
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeFilename(fileName));
        exportCenterService.recordStart(ExportKind.FIELD_AUDIT_CATEGORY_XLSX,
                "分类不准表清单: " + fileName, fileName, null, ExportTrace.fullPath(ctx));
        exportService.exportCategoryIssues(jobId, filter, response.getOutputStream());
    }

    // ==================== 页面 2: 全量字段明细 ====================

    public void queryFields(Context ctx) {
        ctx.json(auditService.queryFields(id(ctx), parseFieldFilter(ctx)));
    }

    public void reviewField(Context ctx) {
        long jobId = id(ctx);
        long fieldId = Long.parseLong(ctx.pathParam("fieldId"));
        FieldReviewRequest req = ctx.bodyAsClass(FieldReviewRequest.class);
        ctx.json(auditService.reviewField(jobId, fieldId, req));
    }

    /** 独立导出 Excel 2: 《字段命名规范整改台账.xlsx》(支持透传页面当前筛选条件) */
    public void exportNamingLedger(Context ctx) throws Exception {
        long jobId = id(ctx);
        FieldItemFilter filter = parseFieldFilter(ctx);
        String fileName = exportService.namingLedgerFileName(jobId);
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeFilename(fileName));
        exportCenterService.recordStart(ExportKind.FIELD_AUDIT_NAMING_XLSX,
                "字段命名规范整改台账: " + fileName, fileName, null, ExportTrace.fullPath(ctx));
        exportService.exportNamingLedger(jobId, filter, response.getOutputStream());
    }

    // ==================== 辅助视图 ====================

    public void listTables(Context ctx) {
        ctx.json(auditService.listTables(id(ctx)));
    }

    public void listConsistency(Context ctx) {
        ctx.json(auditService.listConsistency(id(ctx)));
    }

    // ==================== 用户自定义规则方案中心 ====================

    public void listProfiles(Context ctx) {
        ctx.json(profileService.list());
    }

    public void profileDetail(Context ctx) {
        ctx.json(profileService.detail(id(ctx)));
    }

    public void createProfile(Context ctx) {
        FieldAuditProfileRequest req = ctx.bodyAsClass(FieldAuditProfileRequest.class);
        ctx.json(profileService.create(req));
    }

    public void updateProfile(Context ctx) {
        FieldAuditProfileRequest req = ctx.bodyAsClass(FieldAuditProfileRequest.class);
        ctx.json(profileService.update(id(ctx), req));
    }

    public void deleteProfile(Context ctx) {
        profileService.delete(id(ctx));
        ctx.json(Map.of("ok", true));
    }

    public void resetProfile(Context ctx) {
        String ruleId = ctx.queryParam("ruleId");
        ctx.json(profileService.reset(id(ctx), ruleId));
    }

    public void dryRunProfile(Context ctx) {
        FieldAuditDryRunRequest req = ctx.bodyAsClass(FieldAuditDryRunRequest.class);
        ctx.json(profileService.dryRun(id(ctx), req));
    }

    public void exportProfile(Context ctx) throws Exception {
        var pair = profileService.exportJson(id(ctx));
        String fileName = pair.getFirst();
        byte[] bytes = pair.getSecond().getBytes(StandardCharsets.UTF_8);
        HttpServletResponse response = ctx.res();
        response.setContentType("application/json;charset=utf-8");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeFilename(fileName));
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    public void importProfile(Context ctx) throws Exception {
        UploadedFile file = ctx.uploadedFile("file");
        String jsonText;
        if (file != null) {
            try (var in = file.content()) {
                jsonText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } else {
            jsonText = ctx.body();
        }
        ctx.json(profileService.importJson(jsonText));
    }

    // ==================== 参数解析工具 ====================

    private static long id(Context ctx) {
        return Long.parseLong(ctx.pathParam("id"));
    }

    private static CategoryIssueFilter parseCategoryFilter(Context ctx) {
        return new CategoryIssueFilter(
                ctx.queryParam("systemName"),
                ctx.queryParam("dbIp"),
                ctx.queryParam("dbSchema"),
                splitCsv(ctx.queryParam("reviewCategory")),
                splitCsv(ctx.queryParam("suggestedCategory")),
                ctx.queryParam("catReviewStatus"),
                ctx.queryParam("keyword"),
                ctx.queryParam("sortBy"),
                ctx.queryParam("sortDir"),
                intParam(ctx.queryParam("page"), 1),
                intParam(ctx.queryParam("size"), 50)
        );
    }

    private static FieldItemFilter parseFieldFilter(Context ctx) {
        return new FieldItemFilter(
                ctx.queryParam("systemName"),
                ctx.queryParam("dbIp"),
                ctx.queryParam("dbSchema"),
                splitCsv(ctx.queryParam("reviewCategory")),
                ctx.queryParam("tableName"),
                ctx.queryParam("complianceStatus"),
                ctx.queryParam("severity"),
                splitCsv(ctx.queryParam("ruleCodes")),
                ctx.queryParam("detectSource"),
                ctx.queryParam("reviewStatus"),
                ctx.queryParam("keyword"),
                ctx.queryParam("sortBy"),
                ctx.queryParam("sortDir"),
                intParam(ctx.queryParam("page"), 1),
                intParam(ctx.queryParam("size"), 50)
        );
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static int intParam(String raw, int def) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String encodeFilename(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
