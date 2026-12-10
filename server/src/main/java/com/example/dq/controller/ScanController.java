package com.example.dq.controller;

import com.example.dq.model.ExportKind;
import com.example.dq.model.ScanRequest;
import com.example.dq.service.ExportCenterService;
import com.example.dq.service.ExportService;
import com.example.dq.service.ScanService;
import com.example.dq.service.ScanWordExportService;
import com.example.dq.util.FileLandings;
import com.example.dq.web.Validators;
import io.javalin.http.Context;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 扫描作业(Javalin handler,路由在 WebServer 注册) */
public class ScanController {

    private final ScanService scanService;
    private final ExportService exportService;
    private final ScanWordExportService scanWordExportService;
    private final ExportCenterService exportCenterService;

    public ScanController(ScanService scanService, ExportService exportService,
                          ScanWordExportService scanWordExportService, ExportCenterService exportCenterService) {
        this.scanService = scanService;
        this.exportService = exportService;
        this.scanWordExportService = scanWordExportService;
        this.exportCenterService = exportCenterService;
    }

    public void create(Context ctx) throws Exception {
        ScanRequest req = Validators.validate(ctx.bodyAsClass(ScanRequest.class));
        ctx.json(Map.of("jobId", scanService.createScan(req)));
    }

    /** 扫描默认参数(如并发 worker 线程数),供前端弹窗展示默认值 */
    public void defaults(Context ctx) {
        ctx.json(Map.of("defaultWorkers", scanService.defaultWorkers()));
    }

    public void list(Context ctx) {
        Long datasourceId = ctx.queryParamAsClass("datasourceId", Long.class).getOrNull();
        ctx.json(scanService.listJobs(datasourceId, ctx.queryParam("dbName"), ctx.queryParam("schemaName")));
    }

    public void get(Context ctx) {
        ctx.json(scanService.getJob(jobId(ctx)));
    }

    public void cancel(Context ctx) {
        scanService.cancel(jobId(ctx));
    }

    /** 手动结束任务:中断扫描并放弃挂起的 AI 后续,直接落终态(进度卡 99% 时兜底) */
    public void finish(Context ctx) {
        scanService.finish(jobId(ctx));
    }

    public void resume(Context ctx) {
        scanService.resume(jobId(ctx));
    }

    public void delete(Context ctx) {
        scanService.delete(jobId(ctx));
    }

    public void columns(Context ctx) {
        ctx.json(scanService.getColumns(jobId(ctx), ctx.pathParam("tableName")));
    }

    public void export(Context ctx) throws IOException {
        long jobId = jobId(ctx);
        String filename = URLEncoder.encode("dq-scan-" + jobId + ".xlsx", StandardCharsets.UTF_8);
        // 导出中心:点击即登记「生成中」,统一直存成功后 landed 翻成功(文件名请求期生成,前置与 CD 同一口径)
        exportCenterService.recordStart(ExportKind.SCAN_EXCEL,
                "扫描任务 #" + jobId + " 结果", ExportTrace.decode(filename), null, ExportTrace.fullPath(ctx));
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + filename);
        // tableCols/cols:逗号分隔的列 key(表列表/字段明细 sheet),缺省导出全部列;空值表示只留固定首列
        exportService.export(jobId, splitKeys(ctx.queryParam("tableCols")), splitKeys(ctx.queryParam("cols")),
                response.getOutputStream());
    }

    /** 最新扫描结果导出(每表最近一次表级 DONE 快照,跨任务,不依赖指定任务;无 DONE 数据时 409) */
    public void exportLatest(Context ctx) throws IOException {
        long dsId = ctx.pathParamAsClass("dsId", Long.class).get();
        String schema = ctx.pathParam("schema");
        String safeSchema = FileLandings.INSTANCE.sanitizeFileName(schema, "schema");
        String filename = URLEncoder.encode("dq-scan-latest-" + safeSchema + ".xlsx", StandardCharsets.UTF_8);
        exportCenterService.recordStart(ExportKind.SCAN_EXCEL,
                "数据源 " + scanService.datasourceName(dsId) + "·" + schema + " 最新扫描结果",
                ExportTrace.decode(filename), null, ExportTrace.fullPath(ctx));
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + filename);
        // tableCols/cols 语义同 export;db 为可选库名(无库概念的方言缺省)
        exportService.exportLatest(dsId, ctx.queryParam("db"), schema,
                splitKeys(ctx.queryParam("tableCols")), splitKeys(ctx.queryParam("cols")), response.getOutputStream());
    }

    /** 扫描结果 Word 版(数据库表结构文档),同步渲染下载 */
    public void exportWord(Context ctx) throws IOException {
        long jobId = jobId(ctx);
        String filename = URLEncoder.encode("dq-scan-" + jobId + "-表结构.docx", StandardCharsets.UTF_8);
        exportCenterService.recordStart(ExportKind.SCAN_WORD,
                "扫描任务 #" + jobId + " 表结构文档", ExportTrace.decode(filename), null, ExportTrace.fullPath(ctx));
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + filename);
        scanWordExportService.export(jobId, response.getOutputStream());
    }

    private static long jobId(Context ctx) {
        return ctx.pathParamAsClass("jobId", Long.class).get();
    }

    private static List<String> splitKeys(String param) {
        return param == null ? null : Arrays.asList(param.split(","));
    }
}
