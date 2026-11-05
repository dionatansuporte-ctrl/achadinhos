package br.ofertasdahora.db;

import br.ofertasdahora.util.Cuid;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Acesso ao banco com SQL direto sobre as tabelas criadas pelo Prisma.
 * Cada linha vira um Map com os nomes das colunas ("passwordHash", "createdAt"...), que já são os
 * nomes que o painel espera no JSON. Conversões para ficar igual ao Prisma:
 *  - datas (gravadas em UTC sem fuso) viram Instant ("2026-11-05T12:00:00Z");
 *  - Decimal vira texto ("12.90"), como o Prisma devolve;
 *  - Json vira objeto/lista.
 * Parâmetros: Instant vira Timestamp; Map/List viram JSON; enums vão como texto (stringtype=unspecified).
 */
@Component
public class Db {
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public Db(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<Map<String, Object>> lista(String sql, Object... params) {
        return jdbc.query(sql, parametros(params), (rs, i) -> linha(rs));
    }

    public Optional<Map<String, Object>> um(String sql, Object... params) {
        List<Map<String, Object>> l = lista(sql, params);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public long numero(String sql, Object... params) {
        Long n = jdbc.queryForObject(sql, parametros(params), Long.class);
        return n == null ? 0 : n;
    }

    public int executa(String sql, Object... params) {
        return jdbc.update(sql, parametros(params));
    }

    /** INSERT com id no formato cuid; devolve o id. Colunas na ordem dos pares chave/valor. */
    public String insere(String tabela, Map<String, Object> valores) {
        Map<String, Object> v = new LinkedHashMap<>();
        if (!valores.containsKey("id")) v.put("id", Cuid.novo());
        v.putAll(valores);
        StringBuilder cols = new StringBuilder(), vals = new StringBuilder();
        MapSqlParameterSource p = new MapSqlParameterSource();
        int i = 0;
        for (Map.Entry<String, Object> e : v.entrySet()) {
            if (i > 0) { cols.append(", "); vals.append(", "); }
            cols.append('"').append(e.getKey()).append('"');
            vals.append(":p").append(i);
            p.addValue("p" + i, converte(e.getValue(), true));
            i++;
        }
        jdbc.update("INSERT INTO \"" + tabela + "\" (" + cols + ") VALUES (" + vals + ")", p);
        return String.valueOf(v.get("id"));
    }

    /** UPDATE das colunas informadas na linha com esse id. */
    public int atualiza(String tabela, String id, Map<String, Object> valores) {
        if (valores.isEmpty()) return 0;
        StringBuilder set = new StringBuilder();
        MapSqlParameterSource p = new MapSqlParameterSource("id", id);
        int i = 0;
        for (Map.Entry<String, Object> e : valores.entrySet()) {
            if (i > 0) set.append(", ");
            set.append('"').append(e.getKey()).append("\" = :p").append(i);
            p.addValue("p" + i, converte(e.getValue(), true));
            i++;
        }
        return jdbc.update("UPDATE \"" + tabela + "\" SET " + set + " WHERE id = :id", p);
    }

    /**
     * Parâmetros posicionais :p0, :p1... a partir da lista; também aceita um Map já com nomes.
     * Numa consulta, lista vira os valores de um IN (:p0); Map vira JSON. Em insere/atualiza, lista e Map viram JSON.
     */
    @SuppressWarnings("unchecked")
    private MapSqlParameterSource parametros(Object... params) {
        MapSqlParameterSource p = new MapSqlParameterSource();
        if (params.length == 1 && params[0] instanceof Map<?, ?> m) {
            ((Map<String, Object>) m).forEach((k, v) -> p.addValue(k, converte(v, false)));
            return p;
        }
        for (int i = 0; i < params.length; i++) p.addValue("p" + i, converte(params[i], false));
        return p;
    }

    /** Lista que deve ser gravada como JSON mesmo numa consulta (coluna jsonb num UPDATE escrito à mão). */
    public record Json(Object valor) {}

    private Object converte(Object v, boolean gravando) {
        if (v == null) return null;
        if (v instanceof Instant t) return Timestamp.from(t);
        if (v instanceof Enum<?> e) return e.name();
        if (v instanceof Json j) return jsonTexto(j.valor());
        if (v instanceof Map<?, ?>) return jsonTexto(v);
        if (v instanceof Collection<?> c) return gravando ? jsonTexto(v) : new ArrayList<>(c); // IN (:p0)
        return v;
    }

    private String jsonTexto(Object v) {
        try { return json.writeValueAsString(v); } catch (Exception e) { throw new IllegalArgumentException(e); }
    }

    private Map<String, Object> linha(ResultSet rs) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 1; i <= md.getColumnCount(); i++) m.put(md.getColumnLabel(i), valor(rs.getObject(i)));
        return m;
    }

    private Object valor(Object v) {
        if (v == null) return null;
        if (v instanceof Timestamp t) return t.toLocalDateTime().toInstant(ZoneOffset.UTC);
        if (v instanceof LocalDateTime t) return t.toInstant(ZoneOffset.UTC);
        if (v instanceof BigDecimal d) return d.toPlainString();
        if (v instanceof PGobject o) {
            String tipo = o.getType();
            if (o.getValue() == null) return null;
            if ("json".equals(tipo) || "jsonb".equals(tipo)) {
                try { return json.readValue(o.getValue(), Object.class); } catch (Exception e) { return o.getValue(); }
            }
            return o.getValue(); // enum do Postgres
        }
        return v;
    }
}
