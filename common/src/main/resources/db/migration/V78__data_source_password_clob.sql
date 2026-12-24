-- 数据中台 dpa-jdbc 的 password 是 Base64 编码的 PKCS#8 RSA 私钥(2048 位约 1.6KB,加密后 >2KB),
-- data_source.password_enc 原 VARCHAR(2048) 写入会 22001 超长;放宽为 CLOB(非破坏性,不动数据/语义)。
ALTER TABLE data_source ALTER COLUMN password_enc SET DATA TYPE CLOB;
