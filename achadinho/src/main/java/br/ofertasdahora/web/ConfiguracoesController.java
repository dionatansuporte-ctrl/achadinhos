package br.ofertasdahora.web;

import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.db.Db;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tela Configurações (credenciais das lojas, Telegram, e-mail) e o painel inicial. */
@RestController
public class ConfiguracoesController {
    private final Configuracoes cfg;
    private final Db db;

    public ConfiguracoesController(Configuracoes cfg, Db db) {
        this.cfg = cfg;
        this.db = db;
    }

    @GetMapping("/api/integrations/settings")
    public Map<String, Object> lista() { return Map.of("settings", cfg.descreveTodas()); }

    @PutMapping("/api/integrations/settings")
    public Map<String, Object> salva(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        if (!u.admin()) throw ErroHttp.proibido("Somente administradores podem alterar credenciais.");
        Map<String, String> valores = new HashMap<>();
        if (corpo != null) corpo.forEach((k, v) -> { if (Configuracoes.CHAVES.contains(k) && v != null) valores.put(k, String.valueOf(v)); });
        // Barreira contra o preenchimento automático do navegador: e-mail/senha de login não são credenciais das lojas.
        for (Map.Entry<String, String> e : valores.entrySet()) {
            String k = e.getKey(), v = e.getValue().strip();
            if (v.isEmpty()) continue;
            if (v.contains("@") && !List.of("SMTP_USER", "SMTP_FROM").contains(k)) throw ErroHttp.invalido(k + ": valor parece um e-mail. Informe a credencial da plataforma.");
            if (k.equals("SHOPEE_APP_ID") && !v.matches("\\d{6,}")) throw ErroHttp.invalido("SHOPEE_APP_ID deve conter somente números (ex.: 18305511237).");
            if (k.equals("SHOPEE_SECRET") && v.length() < 16) throw ErroHttp.invalido("SHOPEE_SECRET inválido: a chave da Open API é longa (32+ caracteres).");
            if (k.equals("AMAZON_PARTNER_TAG") && !normalizaTagAmazon(v).matches("[A-Za-z0-9._-]+-\\d{2}")) throw ErroHttp.invalido("Tag da Amazon inválida: use a tag do Associates Central, que termina em -20 (ex.: seunome-20).");
            if (k.equals("ML_CLIENT_ID") && !v.matches("\\d+")) throw ErroHttp.invalido("ML_CLIENT_ID deve conter somente números.");
        }
        cfg.salva(valores, u.id());
        return Map.of("ok", true, "settings", cfg.descreveTodas());
    }

    /** Aceita "tag=seunome-20" ou o link inteiro colado; fica só "seunome-20". */
    static String normalizaTagAmazon(String v) {
        String t = v.strip();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[?&]tag=([^&#\\s]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        if (m.find()) return java.net.URLDecoder.decode(m.group(1), java.nio.charset.StandardCharsets.UTF_8);
        return t.replaceFirst("(?i)^tag=", "");
    }

    @GetMapping("/api/integrations/status")
    public Map<String, Object> status(HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        List<Map<String, Object>> contas = db.lista("SELECT marketplace FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND \"accessToken\" IS NOT NULL", userId);
        java.util.function.Predicate<String> ligada = m -> contas.stream().anyMatch(c -> m.equals(c.get("marketplace")));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("mercadolivre", item(cfg.tem("ML_CLIENT_ID", "ML_CLIENT_SECRET"), ligada.test("MERCADO_LIVRE"), "ML_CLIENT_ID", "ML_CLIENT_SECRET", "ML_REDIRECT_URI"));
        // Shopee Affiliate não tem OAuth: com App ID + Secret salvos, já está pronta.
        boolean shopee = cfg.tem("SHOPEE_APP_ID", "SHOPEE_SECRET");
        r.put("shopee", item(shopee, ligada.test("SHOPEE") || shopee, "SHOPEE_APP_ID", "SHOPEE_SECRET"));
        // Amazon: a tag já gera links; as credenciais da Creators API liberam a busca.
        Map<String, Object> amazon = item(cfg.tem("AMAZON_PARTNER_TAG"), cfg.tem("AMAZON_PARTNER_TAG"), "AMAZON_PARTNER_TAG", "AMAZON_CREDENTIAL_ID", "AMAZON_CREDENTIAL_SECRET");
        amazon.put("api", cfg.tem("AMAZON_CREDENTIAL_ID", "AMAZON_CREDENTIAL_SECRET"));
        r.put("amazon", amazon);
        boolean meta = cfg.tem("META_ACCESS_TOKEN", "META_PHONE_NUMBER_ID");
        r.put("whatsapp", item(meta, meta, "META_ACCESS_TOKEN", "META_PHONE_NUMBER_ID", "META_WABA_ID"));
        boolean ig = cfg.tem("META_ACCESS_TOKEN", "META_IG_USER_ID");
        r.put("instagram", item(ig, ig, "META_ACCESS_TOKEN", "META_IG_USER_ID"));
        boolean tg = cfg.tem("TELEGRAM_BOT_TOKEN");
        r.put("telegram", item(tg, tg, "TELEGRAM_BOT_TOKEN"));
        boolean smtp = cfg.tem("SMTP_HOST", "SMTP_USER", "SMTP_PASS");
        r.put("email", item(smtp, smtp, "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASS", "SMTP_FROM"));
        return r;
    }

    private static Map<String, Object> item(boolean configurado, boolean conectado, String... vars) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", configurado);
        m.put("connected", conectado);
        m.put("vars", List.of(vars));
        return m;
    }

    @GetMapping("/api/dashboard")
    public Map<String, Object> painel(HttpServletRequest req) {
        String id = Usuario.de(req).id();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("products", db.numero("SELECT count(*) FROM \"Product\" p JOIN \"AffiliateAccount\" a ON a.id = p.\"accountId\" WHERE a.\"userId\" = :p0", id));
        r.put("lists", db.numero("SELECT count(*) FROM \"ProductList\" WHERE \"userId\" = :p0", id));
        r.put("automations", db.numero("SELECT count(*) FROM \"Automation\" WHERE \"userId\" = :p0", id));
        String jobs = "SELECT count(*) FROM \"PromotionJob\" j JOIN \"Automation\" a ON a.id = j.\"automationId\" WHERE a.\"userId\" = :p0 AND j.status = :p1";
        r.put("pending", db.numero(jobs, id, "PENDING"));
        r.put("sent", db.numero(jobs, id, "SENT"));
        r.put("failed", db.numero(jobs, id, "FAILED"));
        r.put("channels", db.numero("SELECT count(*) FROM \"Channel\" WHERE \"userId\" = :p0 AND enabled", id));
        r.put("accounts", db.numero("SELECT count(*) FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND \"accessToken\" IS NOT NULL", id));
        return r;
    }
}
