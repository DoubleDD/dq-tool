package com.example.dq.controller;

import com.example.dq.model.ExportKind;
import com.example.dq.service.ExportCenterService;
import com.example.dq.service.PreviewService;
import com.example.dq.util.FileLandings;
import io.javalin.http.Context;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

/** 表数据预览(只读抽样查询;Javalin handler,路由在 WebServer 注册,挂在 /api/datasources/{dsId} 下) */
public class PreviewController {

    private final PreviewService service;
    private final ExportCenterService exportCenterService;

    public PreviewController(PreviewService service, ExportCenterService exportCenterService) {
        this.service = service;
        this.exportCenterService = exportCenterService;
    }

    /** 数据预览:列结构 + 第 page 页 size 行数据 + 全表总数;支持 where/orderBy 原文过滤(DataGrip 风格);page 缺省 1、size 缺省 20 */
    public void preview(Context ctx) throws SQLException {
        long dsId = ctx.pathParamAsClass("dsId", Long.class).get();
        Integer page = ctx.queryParamAsClass("page", Integer.class).getOrDefault(1);
        Integer size = ctx.queryParamAsClass("size", Integer.class).getOrDefault(20);
        ctx.json(service.previewTable(dsId, ctx.queryParam("db"),
                ctx.pathParam("schema"), ctx.pathParam("table"),
                ctx.queryParam("where"), ctx.queryParam("orderBy"), page, size));
    }

    /** 预览全量导出:按预览同一 where/orderBy 口径导出符合条件的前 20 万行 xlsx(流式下载,保持排序) */
    public void export(Context ctx) throws IOException, SQLException {
        long dsId = ctx.pathParamAsClass("dsId", Long.class).get();
        String table = ctx.pathParam("table");
        String safeTable = FileLandings.INSTANCE.sanitizeFileName(table, "table");
        String filename = URLEncoder.encode("dq-preview-" + safeTable + ".xlsx", StandardCharsets.UTF_8);
        String db = ctx.queryParam("db");
        // 导出中心:点击即登记「生成中」,直存成功后 landed 翻成功
        exportCenterService.recordStart(ExportKind.PREVIEW_XLSX,
                "数据预览 " + (db == null || db.isBlank() ? "" : db + ".") + ctx.pathParam("schema") + "." + table,
                ExportTrace.decode(filename), null, ExportTrace.fullPath(ctx));
        HttpServletResponse response = ctx.res();
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + filename);
        service.exportTable(dsId, db, ctx.pathParam("schema"), table,
                ctx.queryParam("where"), ctx.queryParam("orderBy"), response.getOutputStream());
    }
}
