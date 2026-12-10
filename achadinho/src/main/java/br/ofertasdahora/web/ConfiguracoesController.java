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
    private final br.ofertasdahora.envio.MonitorLojas monitor;
    private final org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.whatsapp.WhatsApp> whatsApp;

    public ConfiguracoesController(Configuracoes cfg, Db db, br.ofertasdahora.envio.MonitorLojas monitor, org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.whatsapp.WhatsApp> whatsApp) {
        this.cfg = cfg;
        this.db = db;
        this.monitor = monitor;
        this.whatsApp = whatsApp;
    }

    /** Monitor de envios por loja da tela inicial (2026-12-09): situação, motivo e registro dos erros. */
    @GetMapping("/api/dashboard/stores")
    public Map<String, Object> monitorLojas(HttpServletRequest req) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("stores", monitor.situacao(Usuario.de(req).id()));
        r.put("resetAt", monitor.zeradoEm(Usuario.de(req).id()));
        r.put("emailAlerts", cfg.tem("SMTP_HOST", "SMTP_USER", "SMTP_PASS"));
        String zap = cfg.get("ALERT_WHATSAPP");
        r.put("whatsappAlert", zap == null || zap.isBlank() ? null : zap.replaceAll("@.*", ""));
        return r;
    }

    /**
     * Número que recebe no WhatsApp os avisos do monitor (2026-12-09). Confere se tem WhatsApp (acha o formato com
     * ou sem o nono dígito), salva e manda uma mensagem de teste. Vazio desliga.
     */
    @PostMapping("/api/dashboard/stores/whatsapp")
    public Map<String, Object> avisoWhatsApp(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        if (!u.admin()) throw ErroHttp.proibido("Somente administradores podem mudar o número dos avisos.");
        String d = corpo == null || corpo.get("phone") == null ? "" : String.valueOf(corpo.get("phone")).replaceAll("\\D", "");
        if (d.isEmpty()) {
            cfg.salva(Map.of("ALERT_WHATSAPP", ""), u.id());
            Map<String, Object> r = monitorLojas(req); r.put("message", "Avisos no WhatsApp desligados."); return r;
        }
        if (d.length() == 10 || d.length() == 11) d = "55" + d;
        if (d.length() < 12 || d.length() > 13) throw ErroHttp.invalido("Número inválido. Use DDD + número, por exemplo (44) 99999-8888.");
        // A consulta "tem WhatsApp?" da biblioteca às vezes não responde (2026-12-09: estourou os 20 s com o robô
        // conectado). Aí segue com o número como foi digitado, igual à importação de contatos: o teste mostra se chegou.
        String jid;
        boolean conferido = true;
        try { jid = whatsApp.getObject().resolveTelefone(d, null); }
        catch (br.ofertasdahora.whatsapp.WaSessao.NaoConectado e) { throw ErroHttp.invalido("O WhatsApp do robô não está conectado agora. Conecte em Canais e tente de novo."); }
        catch (Exception e) { jid = br.ofertasdahora.whatsapp.WhatsApp.formatoProvavelBr(d) + "@s.whatsapp.net"; conferido = false; }
        if (jid == null) throw ErroHttp.invalido("Esse número não tem WhatsApp. Confira o DDD e os dígitos.");
        cfg.salva(Map.of("ALERT_WHATSAPP", jid.replaceAll("@.*", "")), u.id());
        Map<String, Object> r = monitorLojas(req);
        try {
            whatsApp.getObject().enviaTexto(jid, "✅ Tudo certo! A partir de agora, quando alguma loja parar de enviar ofertas, eu te aviso por aqui. E quando voltar ao normal também. 😉\n\n_Robô de Ofertas 2.0_", null, null);
            r.put("message", conferido ? "Número salvo! Mandei uma mensagem de teste para ele."
                    : "Número salvo e mensagem de teste enviada. O WhatsApp não confirmou o número a tempo: se o teste não chegar em 1 minuto, me avise.");
        } catch (Exception e) {
            r.put("message", "Número salvo, mas a mensagem de teste não saiu: " + e.getMessage());
        }
        return r;
    }

    /** Botão "Testar" no quadro do monitor (pedido do usuário em 2026-12-09): manda um aviso de teste ao número salvo. */
    @PostMapping("/api/dashboard/stores/whatsapp/test")
    public Map<String, Object> testaAvisoWhatsApp(HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        String zap = cfg.get("ALERT_WHATSAPP");
        if (zap == null || zap.isBlank()) throw ErroHttp.invalido("Cadastre um número primeiro.");
        String hora = java.time.LocalTime.now(java.time.ZoneId.of("America/Sao_Paulo")).withNano(0).withSecond(0).toString();
        String num;
        try {
            num = monitor.enviaZap("🔔 *Teste do aviso*\n\nOi! Se esta mensagem chegou, está tudo certo: quando alguma loja parar de enviar ofertas, eu te aviso por aqui. 😉\n\nTeste das " + hora + "\n_Robô de Ofertas 2.0_", u.id());
        } catch (br.ofertasdahora.whatsapp.WaSessao.NaoConectado e) {
            throw ErroHttp.invalido("O WhatsApp do robô não está conectado agora. Conecte em Canais e tente de novo.");
        } catch (Exception e) {
            throw ErroHttp.invalido("A mensagem de teste não saiu: " + e.getMessage());
        }
        Map<String, Object> r = monitorLojas(req);
        r.put("message", "Mensagem de teste enviada às " + hora + ". Confira no WhatsApp: se não chegar em 1 minuto, me avise.");
        r.put("correctedTo", num.equals(zap.replaceAll("@.*", "")) ? null : num);
        return r;
    }

    /** "Zerar" no monitor: falhas e erros passam a contar de agora (nada é apagado do Histórico). */
    @PostMapping("/api/dashboard/stores/reset")
    public Map<String, Object> zeraMonitor(HttpServletRequest req) {
        monitor.zera(Usuario.de(req).id());
        return monitorLojas(req);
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
            if (k.equals("ML_COOKIES")) {
                // Aceita texto "nome=valor; ...", JSON de extensão de cookies ou "Copiar como cURL"; grava só "nome=valor; ...".
                if (br.ofertasdahora.lojas.MlAfiliado.ehLink(v)) throw ErroHttp.invalido("No campo \"Cookies da sessão de afiliado\" foi colado um link, não cookies. Esse link vai no campo \"ID de afiliado nos links\". Nada foi salvo: corrija e salve de novo.");
                String cookies = br.ofertasdahora.lojas.MlAfiliado.normalizaCookies(v);
                int qtd = br.ofertasdahora.lojas.MlAfiliado.contaCookies(cookies);
                if (qtd > 0 && qtd < br.ofertasdahora.lojas.MlAfiliado.MIN_COOKIES) throw ErroHttp.invalido("Só achei " + qtd + " cookie(s) no que foi colado; a conta logada do Mercado Livre tem dezenas. Copie de novo pela página do gerador de links (F12 → Rede → F5 → botão direito numa chamada de mercadolivre.com.br → Copiar → Copiar como cURL). Nada foi salvo.");
                if (cookies.isEmpty()) throw ErroHttp.invalido("Não reconheci os cookies do Mercado Livre. Cole o texto \"nome=valor; nome2=valor2\", o JSON exportado por uma extensão de cookies ou o \"Copiar como cURL\" de uma página do Mercado Livre com a conta logada.");
                e.setValue(cookies);
                continue;
            }
            if (k.equals("ML_AFFILIATE_TAG") && !v.matches("[\\p{L}\\p{N}._-]{1,80}")) throw ErroHttp.invalido("Etiqueta de afiliado inválida: use só a etiqueta do portal de afiliados do Mercado Livre (letras, números, ponto, traço), sem espaços nem link.");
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
        // Mercado Livre só pela sessão de afiliado (cookies + etiqueta), pedido do usuário em 2026-12-09: o App ID/Secret
        // (OAuth) saiu da tela; os valores antigos ficam guardados, sem uso enquanto a sessão estiver cadastrada.
        boolean mlSessao = cfg.tem("ML_COOKIES") && (cfg.tem("ML_AFFILIATE_TAG") || cfg.tem("ML_AFFILIATE_SUFFIX"));
        r.put("mercadolivre", item(mlSessao, mlSessao, "ML_COOKIES", "ML_AFFILIATE_TAG", "ML_AFFILIATE_SUFFIX"));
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
        // Tela inicial (2026-12-08): envios por dia dos últimos 7 dias (dia de Brasília) e eventos do histórico no período.
        java.time.ZoneId z = java.time.ZoneId.of("America/Sao_Paulo");
        java.time.LocalDate hoje = java.time.LocalDate.now(z);
        java.time.Instant desde = hoje.minusDays(6).atStartOfDay(z).toInstant();
        Map<String, Long> porDia = new HashMap<>();
        for (Map<String, Object> l : db.lista("""
                SELECT to_char((j."sentAt" AT TIME ZONE 'UTC') AT TIME ZONE 'America/Sao_Paulo', 'YYYY-MM-DD') AS dia, count(*) AS n
                FROM "PromotionJob" j JOIN "Automation" a ON a.id = j."automationId"
                WHERE a."userId" = :p0 AND j.status = 'SENT' AND j."sentAt" >= :p1 GROUP BY 1
                """, id, desde)) porDia.put(String.valueOf(l.get("dia")), ((Number) l.get("n")).longValue());
        List<Map<String, Object>> semana = new java.util.ArrayList<>();
        for (int i = 6; i >= 0; i--) {
            String dia = hoje.minusDays(i).toString();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("day", dia); m.put("sent", porDia.getOrDefault(dia, 0L));
            semana.add(m);
        }
        r.put("week", semana);
        r.put("activity7d", db.numero("SELECT count(*) FROM \"AutomationLog\" l JOIN \"Automation\" a ON a.id = l.\"automationId\" WHERE a.\"userId\" = :p0 AND l.\"createdAt\" >= :p1", id, desde));
        return r;
    }
}
