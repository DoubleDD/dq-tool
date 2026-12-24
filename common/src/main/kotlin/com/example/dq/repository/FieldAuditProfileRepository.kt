package com.example.dq.repository

import com.example.dq.model.FieldAuditProfile
import com.example.dq.model.FieldAuditProfileConfig
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.LocalDateTime

/** 规则方案(field_audit_profile)仓储 */
class FieldAuditProfileRepository(private val jdbc: Jdbc) {

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    fun findAll(): List<FieldAuditProfile> =
        jdbc.query(
            "SELECT * FROM field_audit_profile ORDER BY is_default DESC, is_builtin DESC, id ASC",
            mapper = ::mapRow,
        )

    fun findById(id: Long): FieldAuditProfile? =
        jdbc.queryOne("SELECT * FROM field_audit_profile WHERE id = ?", id, mapper = ::mapRow)

    fun findByName(name: String): FieldAuditProfile? =
        jdbc.queryOne("SELECT * FROM field_audit_profile WHERE name = ?", name, mapper = ::mapRow)

    fun findDefault(): FieldAuditProfile? =
        jdbc.queryOne(
            "SELECT * FROM field_audit_profile WHERE is_default = TRUE ORDER BY id ASC LIMIT 1",
            mapper = ::mapRow,
        ) ?: jdbc.queryOne(
            "SELECT * FROM field_audit_profile ORDER BY is_builtin DESC, id ASC LIMIT 1",
            mapper = ::mapRow,
        )

    fun insert(
        name: String,
        description: String?,
        isBuiltin: Boolean,
        isDefault: Boolean,
        config: FieldAuditProfileConfig,
    ): Long {
        val now = Timestamp.valueOf(LocalDateTime.now())
        val json = mapper.writeValueAsString(config)
        return jdbc.tx { conn ->
            if (isDefault) {
                conn.prepareStatement("UPDATE field_audit_profile SET is_default = FALSE").use { it.executeUpdate() }
            }
            conn.prepareStatement(
                """INSERT INTO field_audit_profile
                   (name, description, is_builtin, is_default, config_json, created_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?)""",
                java.sql.Statement.RETURN_GENERATED_KEYS,
            ).use { ps ->
                ps.setString(1, name)
                ps.setString(2, description)
                ps.setBoolean(3, isBuiltin)
                ps.setBoolean(4, isDefault)
                ps.setString(5, json)
                ps.setTimestamp(6, now)
                ps.setTimestamp(7, now)
                ps.executeUpdate()
                ps.generatedKeys.use { rs ->
                    check(rs.next()) { "插入规则方案未返回主键" }
                    rs.getLong(1)
                }
            }
        }
    }

    fun update(
        id: Long,
        name: String,
        description: String?,
        isDefault: Boolean,
        config: FieldAuditProfileConfig,
    ) {
        val now = Timestamp.valueOf(LocalDateTime.now())
        val json = mapper.writeValueAsString(config)
        jdbc.tx { conn ->
            if (isDefault) {
                conn.prepareStatement("UPDATE field_audit_profile SET is_default = FALSE WHERE id <> ?").use { ps ->
                    ps.setLong(1, id)
                    ps.executeUpdate()
                }
            }
            conn.prepareStatement(
                """UPDATE field_audit_profile
                   SET name = ?, description = ?, is_default = ?, config_json = ?, updated_at = ?
                   WHERE id = ?"""
            ).use { ps ->
                ps.setString(1, name)
                ps.setString(2, description)
                ps.setBoolean(3, isDefault)
                ps.setString(4, json)
                ps.setTimestamp(5, now)
                ps.setLong(6, id)
                ps.executeUpdate()
            }
        }
    }

    fun delete(id: Long): Int = jdbc.update("DELETE FROM field_audit_profile WHERE id = ?", id)

    private fun mapRow(rs: ResultSet): FieldAuditProfile {
        val json = rs.getString("config_json")
        val cfg = runCatching { mapper.readValue(json, FieldAuditProfileConfig::class.java) }
            .getOrDefault(FieldAuditProfileConfig())
        return FieldAuditProfile(
            id = rs.getLong("id"),
            name = rs.getString("name"),
            description = rs.getString("description"),
            isBuiltin = rs.getBoolean("is_builtin"),
            isDefault = rs.getBoolean("is_default"),
            config = cfg,
            createdAt = rs.getTimestamp("created_at").toLocalDateTime(),
            updatedAt = rs.getTimestamp("updated_at").toLocalDateTime(),
        )
    }
}
