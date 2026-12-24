-- 模型数据访问主机白名单:仅对可能携带行级业务数据的 3 个模型调用点生效
-- (扫描后 AI 自动打标、数据比对残余对象归一化补配、同名对象二轮消歧)。
-- host 存归一化后的主机名或 IP(小写、去端口/路径);默认放行 C 类内网 192.168.0.0/16 与本机回环地址。
CREATE TABLE IF NOT EXISTS ai_data_whitelist (
    host       VARCHAR(255) PRIMARY KEY,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
