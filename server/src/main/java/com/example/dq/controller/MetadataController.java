package com.example.dq.controller;

import com.example.dq.model.ExportKind;
import com.example.dq.model.SchemaDictDescRequest;
import com.example.dq.model.SchemaDocUpdateRequest;
import com.example.dq.service.ExportCenterService;
import com.example.dq.model.TableDocUpdateRequest;
import com.example.dq.model.TableSystemBatchRequest;
import com.example.dq.service.DataSourceService;
import com.example.dq.service.DbStructExportService;
import com.example.dq.service.MetadataService;
import com.example.dq.service.TableDocService;
import com.example.dq.service.TableSystemService;
import com.example.dq.web.Validators;
import io.javalin.http.Context;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 元数据/浏览(Javalin handler,路由在 WebServer 注册,统一挂在 /api/datasources/{dsId} 下) */
public class MetadataController {

    private final MetadataService service;
    private final TableDocService tableDocService;
    private final TableSystemService tableSystemService;
    private final DbStructExportService dbStructExportService;
    private final DataSourceService dataSourceService;
    private final ExportCenterService exportCenterService;

    public MetadataController(MetadataService service, TableDocService tableDocService,
                              TableSystemService tableSystemService,
                              DbStructExportService dbStructExportService, DataSourceService dataSourceService,
                              ExportCenterService exportCenterService) {
        this.service = service;
        this.exportCenterService = exportCenterService;
        this.tableDocService = tableDocService;
        this.tableSystemService = tableSystemService;
        this.dbStructExportService = dbStructExportService;
        this.dataSourceService = dataSourceService;
    }

    /** 库清单:本地缓存优先;refresh=true 强制从业务库拉最新并覆盖本地缓存;数据源不可达时降级返回缓存 */
    public void listDatabases(Context ctx) throws SQLException {
        writeJson(ctx, service.listDatabases(dsId(ctx), unfiltered(ctx), refresh(ctx)));
    }

    /** schema 清单:本地缓存优先;refresh=true 强制从业务库拉最新并覆盖本地缓存;数据源不可达时降级返回缓存 */
    public void listSchemas(Context ctx) throws SQLException {
        writeJson(ctx, service.listSchemas(dsId(ctx), ctx.queryParam("db"), unfiltered(ctx), refresh(ctx)));
    }

    /** 库列表页概览:schema + 表数量 + 最近一次扫描 */
    /** 库列表页概览:schema + 表数量 + 占用空间 + 最近一次扫描;refresh=true 强制从业务库刷新并覆盖本地缓存 */
    public void listSchemaStats(Context ctx) throws SQLException {
        writeJson(ctx, service.listSchemaStats(dsId(ctx), ctx.queryParam("db"), refresh(ctx)));
    }

    /** 表列表:本地缓存优先;refresh=true 强制从业务库拉最新结构覆盖本地缓存;数据源不可达时降级返回缓存 */
    public void listTables(Context ctx) throws SQLException {
        writeJson(ctx, service.listTables(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"), refresh(ctx)));
    }

    /** 表列表服务端分页:筛选/排序/切片在服务端完成,响应只给当前页与整库汇总(2 万+表不再全量 JSON) */
    public void tablePage(Context ctx) throws SQLException {
        int page = parseIntOrDefault(ctx.queryParam("page"), 1);
        int pageSize = parseIntOrDefault(ctx.queryParam("pageSize"), 100);
        Long filterTagId = parseLongOrNull(ctx.queryParam("filterTagId"));
        List<Long> tagIds = new ArrayList<>();
        for (String raw : ctx.queryParams("tagIds")) {
            Long id = parseLongOrNull(raw);
            if (id != null) tagIds.add(id);
        }
        boolean allItems = "true".equals(ctx.queryParam("all")) || "1".equals(ctx.queryParam("all"));
        writeJson(ctx, service.listTablesPage(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"),
                page, pageSize, ctx.queryParam("keyword"), ctx.queryParam("sort"), ctx.queryParam("order"),
                ctx.queryParam("dataFilter"), filterTagId, tagIds, refresh(ctx), allItems));
    }

    /** 表列表页汇总:schema 下所有基表的字段总数;本地缓存优先,refresh=true 回源覆盖,不可达时降级返回缓存 */
    public void countColumns(Context ctx) throws SQLException {
        writeJson(ctx, service.countColumns(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"), refresh(ctx)));
    }

    /**
     * 整库字段清单(SQL 控制台智能提示):一次返回 schema 下全部 表名+字段名+类型;本地缓存优先。
     * refresh=true 强制从业务库拉最新并覆盖缓存;tables(重复参数 ?tables=a&tables=b)限定表子集分批拉取(防整库一次拉超时)
     */
    public void schemaColumns(Context ctx) throws SQLException {
        List<String> tables = ctx.queryParams("tables");
        if (tables.isEmpty()) {
            writeJson(ctx, service.listSchemaColumns(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"), refresh(ctx)));
        } else {
            writeJson(ctx, service.listSchemaColumns(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"), tables, refresh(ctx)));
        }
    }

    /** 单表字段元数据(结构明细:字段名/类型/注释/约束),未扫描的表也可查看;refresh=true 强制刷新缓存 */
    public void tableColumns(Context ctx) throws SQLException {
        writeJson(ctx, service.listTableColumns(dsId(ctx), ctx.queryParam("db"),
                ctx.pathParam("schema"), ctx.pathParam("table"), refresh(ctx)));
    }

    /** 单表索引结构(索引名/唯一性/索引列),未扫描的表也可查看;refresh=true 强制刷新缓存 */
    public void tableIndexes(Context ctx) throws SQLException {
        writeJson(ctx, service.listTableIndexes(dsId(ctx), ctx.queryParam("db"),
                ctx.pathParam("schema"), ctx.pathParam("table"), refresh(ctx)));
    }

    /** 单表建表 DDL(含索引):本地缓存优先,refresh=true 回源覆盖,不可达时降级返回缓存 */
    public void tableDdl(Context ctx) throws SQLException {
        writeJson(ctx, Map.of("ddl", service.tableDdl(dsId(ctx), ctx.queryParam("db"),
                ctx.pathParam("schema"), ctx.pathParam("table"), refresh(ctx))));
    }

    /** 每张表最近一次 DONE 扫描的信息(表名 -> {jobId, finishedAt}),表列表页点击表名直达最新结果、展示最近扫描时间 */
    public void latestScanJobs(Context ctx) {
        ctx.json(service.latestScanJobsByTable(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema")));
    }

    /** 运行中任务里每张未完成表的分段进度(表名 -> {jobId, status, doneChunks, totalChunks}),表列表页轮询展示"扫描中"进度 */
    public void runningScans(Context ctx) {
        ctx.json(service.runningScansByTable(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema")));
    }

    /** AI 表说明(表名 -> 说明文字),本地查询不连业务库 */
    public void tableDocs(Context ctx) {
        ctx.json(tableDocService.list(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema")));
    }

    /** 表所属系统(表名 -> 系统名),本地查询不连业务库 */
    public void tableSystems(Context ctx) {
        ctx.json(tableSystemService.list(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema")));
    }

    /** 批量设置/清除表所属系统;systemName trim 后空白表示清除,响应 {updated, cleared} */
    public void batchSetTableSystems(Context ctx) {
        TableSystemBatchRequest req = ctx.bodyAsClass(TableSystemBatchRequest.class);
        ctx.json(tableSystemService.batchSet(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"),
                req.getTableNames(), req.getSystemName()));
    }

    /** 触发大模型生成单表说明并落库 */
    public void generateTableDoc(Context ctx) throws SQLException {
        ctx.json(tableDocService.generate(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"),
                ctx.pathParam("table")));
        // 该方法内部经缓存降级编排但响应不走 writeJson:消费并丢弃降级标志,
        // 避免 ThreadLocal 标志残留在 Jetty 线程上串到下一个请求(误带 X-Dq-Cache-Fallback 头)
        service.consumeCacheFallback();
    }

    /** 手动编辑单表说明 */
    public void updateTableDoc(Context ctx) {
        TableDocUpdateRequest req = ctx.bodyAsClass(TableDocUpdateRequest.class);
        ctx.json(tableDocService.update(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"),
                ctx.pathParam("table"), req.getDescription()));
    }

    /** 编辑库级描述(Word 报告「实例描述」列;空白表示清除) */
    public void updateSchemaDescription(Context ctx) {
        SchemaDocUpdateRequest req = ctx.bodyAsClass(SchemaDocUpdateRequest.class);
        service.updateSchemaDescription(dsId(ctx), ctx.queryParam("db"), ctx.pathParam("schema"),
                req.getDescription());
        ctx.json(Map.of("ok", true));
    }

    /** 批量设置库描述:读字典表按库名精准匹配回写 schema_doc,响应 {totalRows, matched, skipped, unmatchedTotal, unmatched} */
    public void applySchemaDictDescriptions(Context ctx) throws SQLException {
        SchemaDictDescRequest req = Validators.validate(ctx.bodyAsClass(SchemaDictDescRequest.class));
        ctx.json(service.applySchemaDescriptionsFromDict(dsId(ctx), req));
    }

    /** 库描述 map(通用表选择器库/schema 栏描述展示):schema_name -> description */
    public void schemaDescriptions(Context ctx) {
        ctx.json(service.schemaDescriptions(dsId(ctx), ctx.queryParam("db")));
    }

    /** 数据源整库表结构 Word 导出(所有白名单过滤后的库),同步渲染下载 */
    public void exportDbStructWord(Context ctx) throws IOException, SQLException {
        long dsId = dsId(ctx);
        String dsName = dataSourceService.get(dsId).getName();
        String filename = URLEncoder.encode(sanitize(dsName) + "-数据库表结构.docx", StandardCharsets.UTF_8);
        // 导出中心:点击即登记「生成中」,直存成功后 landed 翻成功
        exportCenterService.recordStart(ExportKind.DBSTRUCT_WORD,
                "数据源 " + dsName + " 整库表结构", ExportTrace.decode(filename), null, ExportTrace.fullPath(ctx));
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + filename);
        dbStructExportService.export(dsId, response.getOutputStream());
        // 导出内部经缓存降级编排但不走 writeJson:消费并丢弃降级标志,避免残留在 Jetty 线程上串到后续请求
        service.consumeCacheFallback();
    }

    /** 文件名特殊字符转下划线(与 Word 报告产物命名口径一致) */
    private static String sanitize(String name) {
        if (name == null || name.isBlank()) return "datasource";
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private static long dsId(Context ctx) {
        return ctx.pathParamAsClass("dsId", Long.class).get();
    }

    /**
     * 写 JSON 响应。若本次调用因数据源连接失败降级读了本地 H2 缓存,回写响应头
     * `X-Dq-Cache-Fallback: true`,前端据此提示「当前展示的是本地缓存数据」。
     * 注意:body 参数会先于本方法求值(Java 实参从左到右),标志在 service 调用内已就绪
     */
    private void writeJson(Context ctx, Object body) {
        if (service.consumeCacheFallback()) {
            ctx.header("X-Dq-Cache-Fallback", "true");
        }
        ctx.json(body);
    }

    /** all=true 旁路库过滤白名单:仅供编辑对话框「库过滤」页签拉全量列表 */
    private static boolean unfiltered(Context ctx) {
        return "true".equals(ctx.queryParam("all"));
    }

    /** refresh=true 强制从业务库拉最新结构并覆盖本地缓存(缺省读缓存) */
    private static boolean refresh(Context ctx) {
        return "true".equals(ctx.queryParam("refresh"));
    }

    private static int parseIntOrDefault(String value, int defaultValue) {
        if (value == null || value.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static Long parseLongOrNull(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
