package br.ofertasdahora.auth;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Hex;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Senhas (bcrypt, compatível com o bcryptjs) e sessões de login (tabela Session + JWT de 7 dias). */
@Service
public class Sessoes {
    private static final Duration VALIDADE = Duration.ofDays(7);
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(12);
    private final Db db;
    private final Jwt jwt;

    public Sessoes(Db db, Jwt jwt) {
        this.db = db;
        this.jwt = jwt;
    }

    public String hashSenha(String senha) { return bcrypt.encode(senha); }

    /** Hash qualquer (de uma senha aleatória) para conferir quando não há conta: o tempo fica igual ao de uma conta real. */
    private final String hashFalso = bcrypt.encode(Hex.aleatorio(16));

    public boolean confereSenha(String senha, String hash) {
        if (senha == null) return false;
        if (hash == null) { bcrypt.matches(senha, hashFalso); return false; }
        // O bcryptjs grava "$2b$"; o Spring entende "$2a$", "$2b$" e "$2y$".
        try { return bcrypt.matches(senha, hash); } catch (IllegalArgumentException e) { return false; }
    }

    public String abre(String userId) {
        String raw = Hex.aleatorio(32);
        String tokenHash = Hex.sha256(raw);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("userId", userId);
        s.put("tokenHash", tokenHash);
        s.put("expiresAt", Instant.now().plus(VALIDADE));
        s.put("createdAt", Instant.now());
        db.insere("Session", s);
        return jwt.assina(Map.of("sid", tokenHash, "sub", userId), VALIDADE.toSeconds());
    }

    /**
     * Usuário do token, ou vazio se não vale (assinatura errada, vencido, sessão encerrada, usuário não ativo).
     * Erro do banco sobe (vira 503 "tente de novo"), para um soluço do Postgres não deslogar todo mundo.
     */
    public Optional<Map<String, Object>> usuarioDoToken(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        Map<String, Object> p = jwt.confere(token);
        if (p == null || p.get("sub") == null || !(p.get("sid") instanceof String sid)) return Optional.empty();
        return db.um("""
                SELECT u.* FROM "Session" s JOIN "User" u ON u.id = s."userId"
                WHERE s."tokenHash" = :p0 AND s."expiresAt" >= :p1 AND u.status = 'ACTIVE'
                """, sid, Instant.now());
    }

    public void encerraPeloToken(String token) {
        Map<String, Object> p = jwt.le(token);
        if (p != null && p.get("sid") instanceof String sid) db.executa("DELETE FROM \"Session\" WHERE \"tokenHash\" = :p0", sid);
    }

    public void encerraTodas(String userId) {
        db.executa("DELETE FROM \"Session\" WHERE \"userId\" = :p0", userId);
    }
}
