# AGENTS.md — common(共享业务内核)

> 本文件面向 AI 编码代理。这是 dq-tool 的共享内核模块(`:common`),承载 server(Javalin Web 版)的全部业务逻辑。项目文档与代码注释统一使用中文。

## 定位与边界

- **纯 Kotlin JVM 库,无任何 Web/桌面框架依赖**:不得引入 Javalin、Servlet 等壳层依赖
- **纯阻塞 API**:禁止 `suspend fun`,异步/轮询由壳层负责
- **内部 JSON 只用 Jackson 2**(`com.fasterxml`,如 AiService/ScanService/ChunkRunner 自持 mapper);server web 层的 Jackson 3(`tools.jackson`)不得 import 进内核
- 所有数据库差异收敛在 `dialect/` 包,service/scan 层不允许出现库特定 SQL 或分支;标识符必须经 `DbDialect.quote()`
- 扫描调度单元是分段(chunk),状态持久化在 `scan_chunk`,断点续扫只重跑未完成分段

## 结构

```
build.gradle.kts           kotlin("jvm")(版本在根声明)+ HikariCP(api 暴露)/H2/POI+poi-tl/Jackson2/Flyway/slf4j/8 个 Maven JDBC 驱动 runtimeOnly + 数据中台 dpa-jdbc(经 dpa-jdbc-shaded 重定位)
src/main/kotlin/com/example/dq/
  config/AppConfig.kt      内核配置(data class):dataDir/scan/securitySecret/ai 默认值/licensePublicKey;
                           server 由 KernelConfigAdapter 从 yml 映射
  dialect/                 DbDialect + AbstractDialect + 9 方言 + DialectFactory(object 单例,get 返回经
                           MetaReadCachingDialect 装饰的方言:元数据读拦截器——读到库/schema/表/字段/索引等
                           且 meta_* 该粒度未缓存时火忘回填,上下文 MetaReadContext 随连接代理携带)
  discovery/               LanDiscoveryService 局域网实例发现(纯 JDK DatagramSocket 广播心跳+监听,SO_REUSEADDR 同机多实例、macOS 叠加 SO_REUSEPORT 保证广播全员投递,逐目标独立发送互不中断、失败目标 10 分钟冷却防刷屏+重解析自动探测目标,peer 表纯内存;广播目标可注入走回环单测)
  model/                   data class/枚举;3 个请求类带 @field:NotNull/@field:NotBlank(server 用 hibernate-validator 触发);ErrorRecord.kt 为错误中心模型(ErrorEvent/ErrorRecord/ErrorQuery/ErrorPage/ErrorStats + 三枚举)
  repository/              Jdbc.kt 薄封装 + MetaWriteQueue.kt(元数据缓存统一写队列:全局单线程 FIFO,所有 meta_*/schema_stat 写操作经它串行执行,对 H2 元数据表禁止并发写;submit 阻塞等结果=读路径,submitAsync 火忘提交=扫描路径,worker 不等写库)+ 17 仓储(CompareImportRepository:比对导入批次 compare_import 读写,BUILDING/DS_REVIEW/DONE/FAILED 状态机,重启残留 BUILDING 置 FAILED;CompareRepository 任务查询统一左联 compare_import 取来源文件名;TableRelationRepository:ER 表间关系双向存储——table_relation 为最终关系(方向化唯一侧 one/重复侧 many,三态 CANDIDATE/CONFIRMED/REJECTED,新增 reviewed/reviewed_at 标记人工已审核;唯一键幂等 insertIfAbsent;reviewBatch 批量审核+逐条备注),table_relation_original 为大模型推导产出快照(人工审核不改变,导出时与最终关系做差得「关系变化」);RelationInferJobRepository:推导任务进度/终态,启动 failRunningOnStartup 清残留 RUNNING;AiTagBatchTaskRepository:批量 AI 打标后台任务(ai_tag_batch_task,V75 任务表 + V76 table_names 表名清单)进度/终态汇总,重启残留置 FAILED;TableSystemRepository:表所属系统四元组存储,一表一系统,upsert 幂等 + 批量清除;MetaCacheRepository:库/schema 清单(meta_database)+ 表/字段/索引结构本地缓存 + 整库字段清单缓存(meta_schema_column,SQL 控制台智能提示用,支持 schema 级整库覆盖与按表分批覆盖)+ 单表建表 DDL(meta_ddl)与 schema 字段总数(meta_column_count)缓存(断网降级用,行存在即就绪、由结构覆盖刷新按粒度失效),懒加载 + 手动/扫描刷新,meta_cache_flag 区分「未缓存」与「已缓存但为空」;写操作统一走 MetaWriteQueue 全局串行(禁止并发写 H2),replaceTables 整粒度覆盖表清单时清理已删表的子级缓存;**扫描只写不读该缓存**(结构真源永远是原始库,每次扫描/续扫都整粒度覆盖);AiUsageRepository:AI 调用用量流水——独立 H2 库 dqaiusage,含请求/响应内容,记录时快照扫描标签不跨库 join,启动时一次性搬迁主库老数据 migrateLegacyIfEmpty,按日/按场景/按扫描聚合 + 最近明细分页;CompareAiTraceRepository:比对 AI 判定留痕(与用量同库,insert/listByJob/deleteByJob,所有写操作内部 try-catch 只记 warn 绝不上抛——留痕失败不炸比对主流程));ErrorRepository:错误中心单表读写(fingerprint 唯一 upsert 聚合计数、条件分页/统计/批量状态标记/按天数或上限清理))+ SchemaInit(Flyway 迁移封装,location 参数区分主库/AI 用量库脚本目录)
  scan/                    ScanExecutor(线程池)/ ChunkRunner(表 DONE 后联动 TagService 自动打/摘「空表」「备份表」系统标记 + 提交 AutoTagService、ScanDocService 异步入队)/ ScanAiTracker(AI 后续按 job 计数与任务收尾:全部表终态且 AI 清零才置 DONE/FAILED,此前 RUNNING 进度封顶 99%;打标/表描述按 AiKind 分类计数,经 ScanJobView.ai 暴露给前端三段式进度条;reset 供 ScanService.finish 手动结束清零放弃挂起的 AI 后续)/ InterruptRecovery
  service/                 36 个服务(ErrorCenterService 统一错误收集——ERROR/带异常 WARN 日志、前端上报与显式上报统一入 error_record:指纹归一聚合、有界队列 + 单守护写线程异步落库、内核未就绪或写库失败落 logs/error-spool.jsonl 并在 markReady 回灌、保留策略默认 30 天/2 万条,采集自身故障走 dq.error-center.internal(被采集器跳过,防自噬);含 CompareService 数据比对——基准表 vs 多目标表先按对象匹配逻辑对齐、再逐字段比对(匹配逻辑一任务一套:EXACT 编码+名称都相等 / CODE_THEN_NAME 先编码后名称 / CODE_NAME_LLM 残余交大模型归一化,prompt 组装与解析纯函数在 CompareMatchPrompts;老任务 match_mode 空 = 仅按编码,口径不回归);对象身份下沉到目标级(V62):任务级 keyFields 为默认身份/并集,各目标有效身份 = identity_json 人工覆盖 ??「keyFields ∩ 该目标映射键」推导(纯函数 resolveIdentity,提交/审核/执行/导出同一口径,一个都没连 400 拦下),行 map 键为身份列值 trim 后以 \u0001 拼接的组合键(单列即现状);编码/名称两路对齐为纯函数 matchObjects,佐证字段(行政区划/位置/所在河流,经纬度排除;规则识别 CompareEvidence + LLM 兜底 COMPARE_EVIDENCE)做实体解析辅助证据——一致加分、多属性冲突确定性拆(stripStrongConflictNamePairs)、单属性冲突交模型仲裁,缺失≠冲突、判同不判对错,大模型补配未配置/残余超 2000/调用失败一律降级不炸任务并记目标说明;固定 2 线程池,任务/目标/差异明细落 H2,取数主流式单扫(dialect.streamAllSql 无排序无分页 + configureStreamingRead 方言流式开关;服务端语句上限探测 probeServerStatementLimitSeconds 或流式失败自动降级分页 5000,降级原因记目标说明),单侧上限 50 万;差异 SAME/DIFF/MISSING/EXTRA,配对行 object_key 取基准侧键、match_by 记对齐来源;数值字段 BigDecimal 归一、NULL 与空串一致、目标缺列记「字段缺失」按不一致计;比对核心 diffObjects 纯函数可单测;目标级失败不炸任务,重启残留 RUNNING 置 FAILED;批量导入任务落 PENDING 待处理(createPending/confirmMapping/updatePending/start/completePendingMapping,导出文件名跟随任务名)、CompareImportService 比对任务批量导入——一 sheet 一任务:原件落盘留档(口令不落库)、按 类型+地址+端口+库 匹配数据源(共享 DatasourceKeyMatcher,类型取自表格「数据库类型」列)、confirm 快速落库(待新建有口令的先插行 conn_status 空=未实测、无口令直接 ERROR,分组「比对批量导入」)后批次即 DONE、连接实测(批次内同 dsId 去重,ConnectionTester 单条 20s)与字段映射推导(表格锁定+大模型,CompareMappingPrompts 支持 lockedFields)转后台固定 4 线程池逐任务推进(MAPPING_RUNNING→MAPPING_REVIEW/DS_ERROR/IMPORT_ERROR,审核/编辑/直启对 MAPPING_RUNNING 一律拒绝)、重启残留 MAPPING_RUNNING 由 CompareService.recoverUnfinished 转 MAPPING_REVIEW,未配置大模型入口即拦 409)、RelationInferService ER 关系推导(名字匹配通道:整库字段缓存忽略大小写同名命中(搜索名=本名+映射名,aliasOnly 时填了映射名的字段仅映射名、未填映射名的字段仍按本名,命中明细记 info 日志),回源不可达时写数据源 conn_status 标记并降级读 meta_schema_column 缓存推导(验证阶段跳过连接、候选按未验证入库,无缓存则任务判失败;已标记不可达且实测在 5 分钟新鲜窗口内连连接都不取,超窗重测一次);整库字段清单一次拉取失败(如 SQL Server 2005- 缺 sp_columns_100)降级逐表拉取——单表失败跳过该表不炸任务、不回填空缓存,逐表全败才判失败(fetchSchemaColumnsTolerant);语义匹配通道 useSemantic:阶段一表级粗筛——锚点表 vs 全库表分批 100 张/次发 LLM,原料回退 有 table_doc 描述用描述/无描述用表注释/皆无不进 prompt,阶段二字段级精判——逐张相关表把有注释字段与锚点字段发 LLM 求字段对,双通道候选合并 source 优先 NAME_MATCH,单批/单表失败附注 job.error 不炸任务,提交时无 AI 配置才直接失败 → 值交集 distinctSampleSql + 基数 hasDuplicateSql/索引缓存短路验证(样本为空不剔除:交集率/置信度留空、基数只信索引缓存、无佐证暂按锚点侧为一,remark 注明待复核) → 新关系 CANDIDATE 入库(人工已审核的关系在候选合并阶段即跳过、结论保留,原始关系快照同步刷新),单线程守护异步,候选上限 200;prompt 组装/响应解析纯函数在 RelationSemanticPrompts)、TableRelationService 关系三态管理与 ER 图数据组装(全库总图仅确认边+孤儿表/星型含候选边;audit 组装导出用「最终关系/原始关系/关系变化」三份数据,字段对方向无关匹配)、LanShareService 局域网共享编排——实例身份/发现按开关启停/共享出口与拉取导入均复用 Transfer 口径(细则见 docs/wiki/局域网共享.md)、ChangelogService 更新日志——classpath /CHANGELOG.md 解析成版本条目供 /api/changelog,资源缺失兜底空列表、TableSystemService 表所属系统——批量设置/清除,systemName 空白=清除,随 AnnotationTransfer 导出导入、LicenseService、ExportService 扫描结果 Excel 导出——SXSSF 流式写 xlsx,按任务快照(概览/表列表/字段汇总/字段明细/异常表五 sheet)与最新快照(exportLatest:每表最近一次表级 DONE 跨任务取,无 DONE 数据 409,不生成异常表 sheet)双入口,sheet 写入解耦为「表列表+取字段 lambda+表描述 map」、ListExportService 通用列表导出——前端 POST 所见表格数据(表头+行字符串)渲染 xlsx 内存暂存,返回一次性 token 供 GET 下载(取走即删/5 分钟过期)、DataSourceTransferService 数据源导入导出、MetadataTransferService 元数据缓存导入导出——结构缓存 9 表整粒度替换(与「刷新」同口径)+ 派生标注(表说明/标记/ER 关系/数据目录等)按自然键合并,行袋格式按目标表列过滤前向兼容,细则见 docs/wiki/元数据导入导出.md、AnnotationTransferService 标记与描述数据导出/导入——按 name 合并标记、按数据源名匹配表级行、ScanTransferService 扫描记录导出/导入——任务+事件+表/分段/字段明细打包 JSON 跨机迁移,随任务携带表级 USER 标记(定义收文件级 tagDefs)与空表/备份表系统标记关系(只导名字,定义由各实例迁移自建)及表描述,导入时按 name 合并标记、ensure 打标(含系统标记关系,来源记 SYSTEM)、upsert 描述(标注合并失败只记 warning),数据源预检映射,按 数据源+db+schema+created_at 去重,单任务事务插入不中断整批,PreviewService 表数据预览——服务端分页(pageRowsSql 方言分页 + COUNT(*) 实时总数),列结构含字段注释(前端表头第三行展示)、行值序列化字符串/null、单元格截断 1000 字符、exportTable 同过滤/排序口径全量导出(SXSSF 流式 xlsx,pageRowsSql offset=0+limit=20 万行硬上限静默截断,不做 COUNT(*))、SqlConsoleService SQL 控制台——任意 SQL 原文透传(JDBC)执行,有 ResultSet 返回列名(getColumnLabel)+行(上限 1000 行,超出截断标记 truncated),否则返回受影响行数(DDL 可 -1),行值序列化/单元格截断同预览、单条超时同分段扫描,支持选库执行(schema 参数:多库方言走按库分池切 catalog,其余方言经 DbDialect.useSchema/currentSchema 会话级切 schema 并在归还池化连接前恢复防串库)、LocalH2ConsoleService 本地 H2 库(应用自身 dqconfig 配置库)只读查询——SQL 控制台「本地 H2 库(只读)」入口,复用主库连接池,语句级只读校验(首关键字白名单 + H2 解析器 Command.isReadOnly,拒绝 EXPLAIN ANALYZE DELETE 等会真实执行的写语句),schema/表/字段清单供智能提示(细则见 docs/wiki/SQL控制台.md)、SshTunnelService SSH 隧道本地端口转发、AutoTagService 扫描后 AI 自动打标——2 worker 守护线程池,表注释/字段注释/表描述全空时抽样 100 行业务数据发给 LLM 选标记(候选=AI 类型 USER 标记,带标记描述;MANUAL 人工类型不发给大模型),备份表(表名 _copy/_bak/_backup/_tmp + 序号,BackupTableRule)直接跳过不调大模型并清掉该表陈旧 AI 来源标记(系统联动打「备份表」),按任务 auto_tag_mode 三模式处理已有标记(SKIP/APPEND/OVERWRITE),入队/完成经 ScanAiTracker 计数串入扫描收尾,LLM 调用点可注入 fake 便于单测,构造器注入、BatchAiTagService 批量 AI 打标单表逻辑(表列表批量打标弹窗 AI 页签;上下文=表注释+字段注释,经 MetadataService 缓存优先取元数据,不抽样业务数据;复用 AutoTagService 的 buildClassifyPrompt/parseTag;source=AI 幂等落标、已有同标不重复、备份表跳过,requireUsable 供任务提交快速失败)、BatchAiTagTaskService 批量 AI 打标后台任务——提交即返回 taskId,固定 2 线程池逐表执行(模板同 WordReportExportService),任务落 ai_tag_batch_task,后台任务中心 /ai-tag-batch/active|/{id} 跟踪进度与终态汇总(成功/未匹配/跳过失败),重启残留置 FAILED、ScanDocService 扫描后生成表描述——scan_job.gen_doc 开关(默认开),表 DONE 后 2 worker 守护线程异步复用 TableDocService.generate,已有描述/未配大模型/任务终止跳过,入队/完成经 ScanAiTracker 计数串入扫描收尾,LLM 失败按 job 熔断、WordReportService Word 数据调研报告导出——poi-tl 模板渲染(模板 resources/templates/data-survey-report.docx),封面+一~四章全量;取每库最近 DONE 历史快照,所选库全部无 DONE 快照时任务置 FAILED(提交为异步任务,无 HTTP 409),体积快照缺失实时补算;分组 vMerge 表与第三章按 USER 标记分节走 WordReportTables 代码建表(LoopRow 不适用合并组);分析文字经可注入 LLM 调用点生成,失败落「(待人工编写)」、ScanWordExportService 扫描结果 Word 导出(数据库表结构文档)——poi-tl 模板 resources/templates/db-structure-report.docx,纯快照数据同步渲染,三章表清单 LoopRow、四章逐表小节由 TableStructsPolicy 克隆模板原型生成;模板由 scripts/make-word-template-dbstruct.py 改造、DbStructExportService 数据源整库表结构 Word 导出——poi-tl 模板 resources/templates/db-structure-full.docx(scripts/make-word-template-fulldb.py 改造,多库版),导出数据源下所有白名单过滤后的库;数据走 MetadataService 实时元数据(meta_cache 缓存优先,未扫描也可导出),行数/体积为元数据估算;三章按 库→模式、四章按 模式→表 两级循环,由 TableListSectionsPolicy/StructSectionsPolicy 克隆模板原型生成,同步渲染下载、AiUsageService AI 调用 Token/费用统计——AiService 每次调用成功回调记录(场景 TABLE_DOC/AUTO_TAG/WORD_REPORT/TEST),费用按价格配置计算,价格默认 DeepSeek 官方价(2026-08,工作时间输入 9 元/输出 27 元,非工作时间 4.5/13.5 元每百万)且支持峰谷计价开关(默认开,关闭则只用单一输入/输出价,不区分时段;开启时按两档计费:工作时间段可多段,默认 9-12/14-18,按高峰价,其余时间与周末按谷价,时段记 FLAT/PEAK/VALLEY),统计汇总/按日序列/按扫描任务序列(扫描后表描述/自动打标的调用经 scan_job_id 关联)/场景分布/最近明细分页)、SampleExportService 表格批量导入数据源+表数据抽样导出——上传 xlsx 经 SampleTableExcelParser 解析(DataFormatter 取显示字符串,必需列缺失行收集 ROW_SKIPPED),按 dsKey(type|host小写|port|username|database,DM 不含库名)去重,测连 4 线程并发+单条 20s 超时,建档/复用/修复并写 data_source.conn_status 标记,再按 数据源×类别 分组各产出一个 xlsx(首 sheet「预览目录」最后回填,逐表 sampleRowsSql 抽样 50 行,单元格截断 1000),任务目录打包 zip;任务/明细落 sample_export/sample_export_item,单线程 executor;运行中可暂停/恢复(任务级检查点挂起等待,数据源实测与单表查询中途不打断),支持批量删除(完成/失败删记录与产物,暂停中=取消并删,运行/排队跳过),服务重启 PENDING/RUNNING/PAUSED 统一置 FAILED)
  license/LicenseCodec.kt  授权码编解码与 Ed25519 验签(object 纯函数;payload 10 段:第 8 段旧功能段留空兼容、第 9 段菜单列表、第 10 段免鉴权标记;兼容 2/6/7/8 段旧格式)
  license/LicenseMenu.kt   授权码菜单清单(17 项,key 与前端一级路由一致;勾选即侧边栏可见;旧码无菜单段时按旧功能段推导:除 compare/license-admin 外默认开放;error-center=错误中心,查看接口受菜单控制,但前端上报接口 /api/errors/report 永远放行)
  env/ServiceEnv.kt        服务组装器:双 H2 连接池(主库 dqconfig + AI 用量库 dqaiusage)+ 全部 service 对象图,server 启动时构建一次;
                           构造不做持久化重活(建表/迁移/中断恢复),由 initDatabase() 显式完成——
                           server 先绑定端口开窗、前端轮询 /api/health,再调 initDatabase 置就绪;
                           对 Java 友好(属性即 getter,dataSource 暴露给 server 的 AppShutdown)
  env/H2StoreRepair.kt     H2 文件损坏自愈:server 内核线程在 new ServiceEnv 前预检 *.mv.db,
                           确认 MVStore 损坏则重命名备份(不删)+ Recover 导出/RunScript 重建,失败以空库兜底(详见 桌面版与数据目录 wiki)
  util/CryptoUtil.kt       AES-GCM(数据库密文);TransferCrypto(导出文件固定口令)/NavicatCrypto(.ncx 密码解密);TransferJson(三种导出文件 JSON 解析入口:UTF-8 优先、GB18030 兜底且记 warn 日志、忽略未知字段);
                           JdbcUrlRewriter(JDBC URL host:port 解析与改写,SSH 隧道用);
                           JvmTmpDir(JVM 全局临时目录重定向到数据目录 tmp/:系统临时目录会被清扫导致 SXSSF 导出 NoSuchFileException,DqApplication.main 早期 redirect,内含 POI 策略重建与残留清扫)
src/main/resources/db/migration/
  V1__baseline.sql         共有表全量建表
  V2__license_info.sql     授权信息表 + 老库列补齐(ALTER IF NOT EXISTS)
  V3__tag.sql              表标记:tag_def(含系统「空表」标记幂等插入)+ table_tag(外键级联删除)
  V4__data_source_ssh.sql  数据源 SSH 隧道配置列(ALTER IF NOT EXISTS;三个秘密字段加密存储)
  V5__data_source_schema_filter.sql  数据源库过滤白名单列(ALTER IF NOT EXISTS;逗号分隔,空=不过滤)
  V6__license_record.sql   授权码签发留档表(授权码管理,仅配置签发私钥的管理员实例;含绑定的软件版本号)
  V7__scan_job_auto_tag.sql  scan_job.auto_tag 列(AI 自动打标开关,ALTER IF NOT EXISTS;持久化保证断点续扫/重启后续扫仍读到开关)
  V8__schema_doc.sql         库级描述表 schema_doc(库列表页可编辑,Word 报告「实例描述」列)
  V9__report_export.sql       Word 报告异步导出任务表 report_export(任务列表轮询进度)
  V10__meta_cache.sql        结构元数据本地缓存:meta_table(表清单/注释/估算行数/体积)/meta_column(字段)/meta_index(索引列展开多行)+ meta_cache_flag(缓存存在标记)
  V11__scan_job_workers.sql   scan_job.workers 列(并发线程数,留空用全局默认)
  V12__license_record_features.sql  license_record.features 列(授权码功能列表留档,8 段新格式;旧记录 NULL=仅基础功能)
  V13__system_settings.sql    系统设置单行表(全局扫描默认值覆盖,NULL=用配置默认)
  V14__scan_job_gen_doc.sql   scan_job.gen_doc 列(扫描后生成表描述开关,默认 TRUE)
  V15__tag_description.sql    tag_def.description 列(标记描述,供 AI 自动打标理解标记含义)
  V16__ai_usage_log.sql      AI 调用用量流水表(场景/模型/输入输出 total token/费用/峰谷时段;2026-08 已迁独立库,主库此表仅为搬迁源,不再写入)
  V17__ai_config_price.sql   ai_config 计费价格列(峰谷计价开关 peak_valley_enabled、工作时间高峰输入/输出价(关闭时兼任单一价)、非工作时间谷价输入/输出价、工作时间段 work_periods(可多段,HH:mm-HH:mm,...)、周末按谷价;NULL=用默认 DeepSeek 价)
  V18__data_source_group.sql  data_source.group_name 列(数据源分组名,自由文本,空=未分组;ALTER IF NOT EXISTS)
  V19__system_settings_browser.sql  system_settings.browser_app 列(应用模式首选浏览器 id,NULL=自动;清单由 server 壳层探测,ALTER IF NOT EXISTS)
  V20__ai_usage_log_split_cost.sql  ai_usage_log 输入/输出分项费用列 prompt_cost/completion_cost(统计页悬停分项金额;老数据 NULL=无分项)
  V21__ai_usage_log_scan_job.sql    ai_usage_log.scan_job_id 列(扫描触发的表描述/自动打标调用关联扫描任务,其余为 NULL;统计页趋势图「按扫描」维度)
  V22__meta_table_no_columns.sql    meta_table.no_columns 列(无字段标记:扫描/续扫/字段明细访问发现表没有字段时置 TRUE 供跳过;replaceTables 覆盖刷新自动还原)
  V23__kingbase_multi_db.sql        Kingbase 升级多库方言:清空存量 KINGBASE 数据源的 schema 级旧白名单(新口径下白名单作用于数据库级,旧值匹配不到任何数据库)
  V24__sample_export.sql            表格批量导入+抽样导出:sample_export/sample_export_item 任务与明细表 + data_source.conn_status/conn_error/conn_checked_at 连接状态标记列(ALTER IF NOT EXISTS)
  V25__scan_job_db_version.sql      scan_job.db_version 列(目标数据库版本号,任务创建时从连接元数据快照;ALTER IF NOT EXISTS)
  V26__sample_export_item_sample_limit.sql  sample_export_item.sample_limit 列(抽样导出按 Excel「数据量」列逐表控制抽样条数,NULL=默认 50;ALTER IF NOT EXISTS)
  V27__meta_schema_column.sql     SQL 控制台整库字段清单本地缓存 meta_schema_column(listSchemaColumns lite 版:表名/字段名/展示类型/注释);缓存标记复用 meta_cache_flag(kind=SCOLUMN,table_name 空串=schema 级,具体表名=分批缓存)
  V28__manual_collect.sql         人工采集:manual_collect 收藏清单表(数据源+库+schema+表四元组唯一,table_comment 注释快照;无外键,数据源删除后记录保留)
  V29__meta_database.sql          库/schema 清单本地缓存 meta_database(db_name 空串=数据源级库清单,db_name=库名=该库 schema 清单;ordinal 保持方言返回顺序);缓存存全量、白名单读取路径过滤;标记复用 meta_cache_flag(kind=DATABASE/SCHEMA)
  V30__tag_def_tag_type.sql       tag_def.tag_type 列(标记类型数字码:0=系统 / 1=可用于AI打标 / 2=仅用于人工打标,AI 自动打标只把类型 1 发给大模型;存量 USER 默认 1 保持旧行为,空表标记置 0)
  V31__table_system.sql           表所属系统 table_system(数据源+库+schema+表四元组唯一,一表一系统;独立于 tag 标记体系,随 AnnotationTransfer 导出导入)
  V32__table_tag_source.sql       table_tag.source 列(打标来源:MANUAL 人工打标 / AI 自动打标 / SYSTEM 系统联动-空表标记;存量默认 MANUAL,空表标记关系修正为 SYSTEM;字段明细页「标签」页签按 人工/系统 区分展示)
  V33__lan_share.sql             局域网共享:system_settings 加 lan_enabled/instance_id/instance_name 三列(ALTER IF NOT EXISTS)
  V34__lan_manual_peers.sql      局域网共享:system_settings.lan_manual_peers 列(手动添加实例清单,逗号分隔 host:port;广播发现不可用的网络按地址直连探测)
  V35__table_relation.sql        ER 关系推导:table_relation(表间关系三态:方向化 one/many 侧存储,四元组+两端表字段六元组唯一,无外键)+ relation_infer_job(推导任务进度/终态)
  V36__object_dir.sql            对象管理(数据目录):object_dir(目录树,datasource_id+parent_id+name 唯一,parent_id=0 为根)+ object_table(目录挂载表,四元组唯一)+ object_table_rel(挂载表的关系表清单,四元组唯一;无外键,删目录由 service 层 tx 级联)
  V37__object_table_rel_kind.sql object_table.rel_kind 列(挂载表与目录的关系类型:INCLUDE=包含/ASSOC=关联,NULL=未指定,目录图连线上展示;ALTER IF NOT EXISTS)
  V38__object_table_rel_rel_kind.sql object_table_rel.rel_kind 列(关系表与挂载表的关系类型,口径同 V37,展示在 挂载表→关系表 连线上;ALTER IF NOT EXISTS)
  V39__data_source_conn_kind.sql     data_source.conn_kind 列(连接错误分类:UNREACHABLE 网络不可达/AUTH 认证失败/OTHER;元数据回源失败降级本地缓存用;ALTER IF NOT EXISTS)
  V40__meta_ddl_column_count.sql    断网降级补齐:meta_ddl(单表建表 DDL 整粒度缓存)+ meta_column_count(schema 字段总数,0 为合法值,行存在即就绪,无 flag)
  V41__meta_sync.sql                元数据批量同步(数据源页「刷新」):meta_sync_job(任务)+ meta_sync_item(逐数据源明细,名称快照);重启残留任务置 FAILED
  V42__wide_metadata_text_columns.sql 结构/扫描快照的源库文本列放宽为 CLOB(meta_column.display_type/default_value/comment、meta_schema_column.col_type/comment、meta_table.comment、scan_column.column_type/column_comment/default_value、scan_table.comment):MySQL ENUM 的完整 COLUMN_TYPE、PG/Oracle 无上限的注释与默认值会超出原 VARCHAR 列宽而让整批刷新/扫描写入失败(22001);只放宽列类型、不截断不丢数据(名称类列受各库标识符上限约束,保持 VARCHAR(256))
  V43__compare_job.sql           数据比对:compare_job(任务,含基准表/主键/比对字段 JSON/进度/归档)+ compare_target(目标,名称快照+缺失/多余/不一致计数+覆盖率/字段一致率/完整率/综合评分四比率)+ compare_diff(差异明细,SAME/DIFF/MISSING/EXTRA,DIFF 行 diff_json 逐字段);无外键,删任务 service 层 tx 级联
  V44__compare_target_count.sql  compare_target.target_count 列(目标表实际总行数,导出总览「条数/与基准差」用;老任务 NULL=未采集)
  V45__compare_job_display_field.sql  compare_job.display_field 列(差异明细「对象」列显示名字段,NULL/空串=自动口径)
  V46__object_dir_sort_order.sql  object_dir.sort_order 列(对象管理同级目录手工排序序号:存量按同级 (created_at, id) 回填、新建取同级 max+1 追加末尾,默认顺序=创建时间顺序;页面拖动排序走 reorderDirs 整体重写)
  V47__relation_review.sql        ER 关系人工审核留痕:table_relation_original(原始关系 = 大模型推导产出快照,人工审核不改变,导出时与最终关系做差得「关系变化」)+ table_relation.reviewed/reviewed_at(人工已审核标记:确认/否决/人工补充置真,重新推导不再覆盖);存量按「当前推导属性 + 状态 CANDIDATE」回填原始快照(人工补充 MANUAL 不回填,体现为人工新增)
  V48__compare_target_field_mapping.sql  compare_target.field_mapping_json 列(新建向导第四步人工连线的字段映射:基准字段名 → 目标列名 JSON,可空;空 = 按字段名忽略大小写自动匹配,老任务兼容)
  V49__compare_match_mode.sql    数据比对对象匹配逻辑:compare_job.match_mode(EXACT/CODE_THEN_NAME/CODE_NAME_LLM,空 = 老任务仅按编码)+ compare_target.code/name/ai_matched_count(三路命中数)+ compare_diff.match_by(该行对象对齐来源 CODE/NAME/LLM)
  V50__compare_job_compare_mode.sql  数据比对对比模式:compare_job.compare_mode(ROW 行级=仅身份字段人工连线 / COLUMN 列级=全量信息字段+大模型预生成映射人工审核,空=行级老任务兼容;执行引擎同一套 fields/mapping 驱动,模式只影响向导默认字段与映射来源)
  V51__license_record_menus.sql  授权码留档:license_record.menus(开放菜单段,10 段新格式)+ bypass_auth(免接口鉴权标记,演示用;旧记录 NULL 展示时按旧功能段推导菜单)
  V52__license_record_remark.sql 授权码留档:license_record.remark 列(签发方备注,仅管理端展示,不写入授权码 payload)
  V53__scan_job_sample_rows.sql    scan_job.sample_rows 列(任务级采样行数,NULL=用全局默认;规划采样表时快照进 scan_table.sample_rows,续扫口径不变;ALTER IF NOT EXISTS)
  V54__scan_job_auto_tag_mode.sql  scan_job.auto_tag_mode 列(AI 自动打标对已有标记表的处理模式:SKIP 跳过(默认,老行为)/APPEND 增量追加/OVERWRITE 全量覆盖仅替换 AI 旧标记;ALTER IF NOT EXISTS)
  V55__tag_backup.sql            系统「备份表」标记(kind=BACKUP,tag_type=0 系统、不作为 AI 候选;表名 _copy/_bak/_backup/_tmp + 可选序号结尾,见 BackupTableRule,扫描后由 TagService.syncBackupTag 自动打/摘);按 name 幂等合并同名存量人工标记并转系统标记
  V56__error_record.sql          错误中心:error_record(指纹唯一聚合错误,来源/级别/类型/消息/堆栈/上下文/次数/首末时间/状态/备注;前端上报、后端日志、数据库、任务与启动异常统一入口)
  V57__meta_sync_item_tables.sql 元数据同步表级选择:meta_sync_item.tables_json 列(该明细要同步的表清单 JSON,NULL/空=整数据源同步旧行为)
  V58__meta_sync_item_schemas.sql 元数据同步库/schema 级选择:meta_sync_item.schemas_json 列(该明细要同步的库/schema 清单 JSON,NULL/空=非 schema 级;三粒度同数据源优先级:整库 > schema > 表)
  V59__compare_import.sql         比对任务批量导入:compare_job 加 pending_reason/object_category/import_id 三列(ALTER IF NOT EXISTS;PENDING 待处理为静止状态,不进执行器、重启仅把残留 MAPPING_RUNNING 转 MAPPING_REVIEW、删除/归档放行)+ compare_import 批次表(原件落盘 compare-imports/batch-<id>/ 留档、数据源映射报告、任务清单)
  V60__compare_data_updated_at.sql 比对导出总览「数据最新更新时间」:compare_job.base_data_updated_at + compare_target.data_updated_at 快照列(比对执行时探测时间字段取 MAX 落库,老任务 NULL 导出留空)
  V61__meta_database_multi_db_cleanup.sql 多库方言库清单缓存污染清理:schema 名误写 meta_database 的 db_name='' 槽位(库清单),按 SCHEMA 标记判定删除,下次访问回源重建
  V62__compare_target_identity.sql 比对目标级身份字段:compare_job.key_fields_json(任务级身份字段数组,NULL=老任务由 key_field 退化 [keyField])+ compare_target.identity_json(目标级人工覆盖 {"keys":[...]},NULL=按 keyFields ∩ 映射键推导)(ALTER IF NOT EXISTS)
  V63__compare_target_no_key_rows.sql 比对目标身份列为空的行数 compare_target.no_key_rows(身份列为空的行以行内代理键进比对,编码路不参与、名称/大模型可配对;target_count/base_count 同为实际读到的总行数;ALTER IF NOT EXISTS)
  V70__compare_sample_rows.sql    比对抽样:compare_job.sample_rows 列(任务级抽样条数,NULL=全量;抽样 = 双侧各按身份列排序取前 N 条,loadRows 读满即停;校验 1~500000)
  V71__system_settings_heartbeat.sql  页面心跳间隔:system_settings.heartbeat_interval_seconds 列(秒,NULL=默认 5;系统设置页「页面心跳」秒/分/时可调,桌面看门狗按 max(配置超时, 3 个间隔) 判窗口关闭)
  V72__compare_target_display_name.sql 比对目标自定义显示名 compare_target.display_name(VARCHAR(256) 可空;向导清单铅笔编辑,展示回落链 自定义名 > 库描述(schema_doc) > ds_name 快照,导出侧在库描述前多一级 table_system 登记;重跑保留)
  V73__compare_job_display_fields.sql 比对对象名称字段多选:compare_job.display_fields_json(基准字段名 JSON array,有序;取值=按顺序第一个非空值,与身份字段互斥;NULL=老任务由 display_field 单列退化,旧列继续写第一项;ALTER IF NOT EXISTS)
  V74__compare_job_schema_dict.sql   比对库/模式名反查字典:compare_job.schema_dict_json(字典表配置 JSON:数据源+库+schema+表+现有名称/真实库/真实模式三字段,字段名落库前归一为实际列名;仅影响导出 xlsx 表名第三行反查替换,NULL=不反查;ALTER IF NOT EXISTS)
  V75__ai_tag_batch_task.sql    批量 AI 打标后台任务:ai_tag_batch_task(状态机 PENDING/RUNNING/DONE/FAILED,stage=当前表名,progress_done/total 逐表推进,终态汇总 tagged/unmatched/skipped_count;后台任务中心跟踪进度,重启残留置 FAILED)
  V76__ai_tag_batch_task_tables.sql 批量 AI 打标任务表名清单:ai_tag_batch_task.table_names CLOB(打标表名 JSON 数组,active 视图带出让表列表页对打标中的表显示标记列 loading;ALTER ADD COLUMN IF NOT EXISTS 幂等)
  V77__field_audit.sql             表分类复核与字段命名规范检查:field_audit_profile(用户可维护规则方案)+ field_audit_job(任务与规则快照)+ field_audit_table(清单有效表/数据源匹配/AI分类复核)+ field_audit_field(全量字段明细)+ field_audit_consistency(跨表一致性 C01~C03);无外键,Service 层事务级联清理,重启残留置 FAILED
src/main/resources/db/migration-aiusage/   AI 用量独立库(dqaiusage)迁移脚本,独立 flyway_schema_history
  V1__ai_usage_log.sql      用量流水全量建表:token/费用/峰谷时段 + scan_job_id + 扫描标签快照(scan_label/scan_created_at)+ 请求/响应内容(request_content/response_content CLOB,记录截断 5 万字符,供 prompt 调优回溯)
  V2__compare_ai_trace.sql  比对 AI 判定留痕表 compare_ai_trace:比对阶段每次大模型调用一行(job_id/target_id/target_label 快照不跨库 join、scene/stage(RESIDUE/SAME_NAME/MAPPING/TIME/EVIDENCE)/batch_no、request/response 同 5 万字符截断、result_json 逐条结构化判定结果;随比对任务删除级联清理)
  V3__compare_ai_trace_duration.sql  compare_ai_trace.duration_ms 列(调用耗时毫秒,成功/失败都记;老数据 NULL)
src/test/kotlin/           方言/分段/级联删除/标记(TagRepository/TagService)/AI prompt/授权码/Flyway 迁移单测 + Testcontainers 端到端(MySQL/PG/SQLServer;SSH 隧道 SshTunnelIntegrationTest:linuxserver/openssh-server 跳板机 + MySQL 网络别名,注意该镜像 sshd 监听 2222 且默认 AllowTcpForwarding no 需 custom-cont-init.d 打开)
```

## 库表结构变更(取代旧 schema.sql 追加 ALTER 规则)

- 一律新增 `db/migration/V{n}__描述.sql`;**已发布的迁移文件禁止修改**(Flyway checksum 校验)
- 不允许破坏性变更(DROP/改列类型);新库从 V1 全量执行,老库 baseline 后增量执行,两条路径必须收敛
- `SchemaInit.run` 已配置 `baselineOnMigrate(true)` + `baselineVersion("1")`,勿改
- **快速路径(2026-08 启动优化)**:迁移脚本随软件版本固定,`SchemaInit.run` 先查 `flyway_schema_history`
  最新成功版本并与 classpath 扫描出的最大脚本版本比较,已是最新(≥)直接跳过 Flyway(实测省 ~0.8s 启动);
  无 history 表(新库/老库)、脚本扫描失败等一切异常都回落执行 Flyway,宁慢勿错。返回 Boolean 表示是否实际执行
- **迁移前自动备份(2026-12)**:存量文件库(`dqconfig` / `dqaiusage`)每次实际执行新版本迁移前,`SchemaInit.run` 通过 H2 在线热备 `BACKUP TO` 原子写出 `<dataDir>/backups/<db>-v<旧>-to-v<新>-<时间>.zip`,每库独立保留最近 2 个版本备份(同版本重试复用原干净快照,备份异常只记日志不阻断启动)

## 构建与测试

```bash
./gradlew :common:test    # 在仓库根目录执行;Testcontainers 需 Docker
```

- OrbStack 用户:`DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock ./gradlew :common:test`
- 达梦/金仓/OceanBase/Oracle/瀚高 方言无自动化覆盖,改动只能接真实环境手动验证
- LLM 实际调用无自动化覆盖(prompt 组装有 AiServiceTest)
