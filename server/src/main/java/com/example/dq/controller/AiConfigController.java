package com.example.dq.controller;

import com.example.dq.model.AiConfigRequest;
import com.example.dq.model.AiDataWhitelistRequest;
import com.example.dq.model.AiDataWhitelistView;
import com.example.dq.service.AiConfigService;
import com.example.dq.service.AiEndpointGuard;
import io.javalin.http.Context;
import java.util.List;

/** AI 大模型接口配置(全局单条,页面可视化维护) */
public class AiConfigController {

    private final AiConfigService service;
    private final AiEndpointGuard guard;

    public AiConfigController(AiConfigService service, AiEndpointGuard guard) {
        this.service = service;
        this.guard = guard;
    }

    public void get(Context ctx) {
        ctx.json(service.get());
    }

    public void save(Context ctx) {
        service.save(ctx.bodyAsClass(AiConfigRequest.class));
    }

    /** 测试连通性:按请求参数(未保存也可)合并已存配置后调用大模型接口;成功返回「连接成功」 */
    public void test(Context ctx) {
        service.test(ctx.bodyAsClass(AiConfigRequest.class));
        ctx.json(java.util.Map.of("message", "连接成功"));
    }

    /** 模型数据访问主机白名单(仅 AI 配置页隐蔽入口使用,不随普通配置回显) */
    public void getDataWhitelist(Context ctx) {
        ctx.json(new AiDataWhitelistView(guard.listWhitelist()));
    }

    /** 整体替换模型数据访问主机白名单;条目可为主机名/IP/host:port/完整 URL,后端归一为小写主机名 */
    public void saveDataWhitelist(Context ctx) {
        AiDataWhitelistRequest req = ctx.bodyAsClass(AiDataWhitelistRequest.class);
        List<String> hosts = req.getHosts() == null ? List.of() : req.getHosts();
        ctx.json(new AiDataWhitelistView(guard.replaceWhitelist(hosts)));
    }
}
