package br.ofertasdahora.config;

import br.ofertasdahora.auth.Cripto;
import br.ofertasdahora.db.Db;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Credenciais das plataformas. Precedência: valor salvo pela tela (banco, criptografado) > .env.
 * Cache de 10 s para não consultar o banco a cada envio.
 */
@Service
public class Configuracoes {
    public static final List<String> CHAVES = List.of(
            "ML_CLIENT_ID", "ML_CLIENT_SECRET", "ML_REDIRECT_URI", "ML_AFFILIATE_TAG", "ML_COOKIES",
            "SHOPEE_APP_ID", "SHOPEE_SECRET", "SHOPEE_AFFILIATE_SUFFIX", "ML_AFFILIATE_SUFFIX",
            "AMAZON_PARTNER_TAG", "AMAZON_CREDENTIAL_ID", "AMAZON_CREDENTIAL_SECRET",
            "META_ACCESS_TOKEN", "META_PHONE_NUMBER_ID", "META_WABA_ID", "META_IG_USER_ID", "META_API_VERSION",
            "TELEGRAM_BOT_TOKEN", "TELEGRAM_API_ID", "TELEGRAM_API_HASH", "TELEGRAM_USER_SESSION",
            "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASS", "SMTP_FROM",
            // Número que recebe no WhatsApp os avisos do monitor de envios (loja parada / voltou), 2026-12-09.
            "ALERT_WHATSAPP");

    /** Identificadores públicos podem aparecer por extenso; segredos, não. */
    private static final Set<String> PUBLICAS = Set.of("SHOPEE_AFFILIATE_SUFFIX", "ML_AFFILIATE_SUFFIX", "ML_AFFILIATE_TAG", "AMAZON_PARTNER_TAG",
            "AMAZON_CREDENTIAL_ID", "ML_REDIRECT_URI", "META_API_VERSION", "ML_CLIENT_ID", "SHOPEE_APP_ID",
            "META_PHONE_NUMBER_ID", "META_WABA_ID", "META_IG_USER_ID", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_FROM", "TELEGRAM_API_ID", "ALERT_WHATSAPP");

    private static final long TTL_MS = 10_000;
    private final Db db;
    private volatile Map<String, String> cache = new HashMap<>();
    private volatile long lidoEm = 0;

    public Configuracoes(Db db) { this.db = db; }

    private synchronized void recarrega() {
        Map<String, String> novo = new HashMap<>();
        for (Map<String, Object> r : db.lista("SELECT key, \"valueEnc\" FROM \"AppSetting\"")) {
            try {
                novo.put((String) r.get("key"), Cripto.decifra((String) r.get("valueEnc")));
            } catch (RuntimeException e) {
                // Gravado com outra TOKEN_ENCRYPTION_KEY: ignora e vale o .env.
            }
        }
        cache = novo;
        lidoEm = System.currentTimeMillis();
    }

    private void atualizado() {
        if (System.currentTimeMillis() - lidoEm > TTL_MS) recarrega();
    }

    /** Valor efetivo: o salvo na tela, senão o .env. */
    public String get(String chave) {
        atualizado();
        String v = cache.get(chave);
        if (v != null && !v.isEmpty()) return v;
        return DotEnv.get(chave);
    }

    public boolean tem(String... chaves) {
        for (String c : chaves) if (get(c) == null) return false;
        return true;
    }

    /** De onde veio o valor (tela de Configurações), nunca o segredo inteiro. */
    public Map<String, Object> descreve(String chave) {
        atualizado();
        String salvo = cache.get(chave);
        String env = DotEnv.get(chave);
        String valor = salvo != null && !salvo.isEmpty() ? salvo : env != null ? env : "";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", chave);
        m.put("filled", !valor.isEmpty());
        m.put("source", salvo != null && !salvo.isEmpty() ? "painel" : env != null ? "env" : "vazio");
        m.put("masked", mascara(chave, valor));
        return m;
    }

    public List<Map<String, Object>> descreveTodas() {
        return CHAVES.stream().map(this::descreve).toList();
    }

    private static String mascara(String chave, String valor) {
        if (valor.isEmpty()) return "";
        if (PUBLICAS.contains(chave)) return valor;
        // Cookies da sessão do Mercado Livre: nem o final aparece, só quantos são.
        if (chave.equals("ML_COOKIES")) return "•••• (" + valor.split("; ").length + " cookies)";
        return valor.length() <= 4 ? "••••" : "••••" + valor.substring(valor.length() - 4);
    }

    /** Grava o que veio da tela. Texto vazio remove o valor salvo. */
    public void salva(Map<String, String> valores, String userId) {
        for (Map.Entry<String, String> e : valores.entrySet()) {
            if (!CHAVES.contains(e.getKey())) continue;
            String v = e.getValue() == null ? "" : e.getValue().strip();
            if (v.isEmpty()) {
                db.executa("DELETE FROM \"AppSetting\" WHERE key = :p0", e.getKey());
                continue;
            }
            db.executa("""
                    INSERT INTO "AppSetting" (key, "valueEnc", "updatedAt", "updatedBy") VALUES (:p0, :p1, :p2, :p3)
                    ON CONFLICT (key) DO UPDATE SET "valueEnc" = EXCLUDED."valueEnc", "updatedAt" = EXCLUDED."updatedAt", "updatedBy" = EXCLUDED."updatedBy"
                    """, e.getKey(), Cripto.cifra(v), Instant.now(), userId);
        }
        recarrega();
    }
}
