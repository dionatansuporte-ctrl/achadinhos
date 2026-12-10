package br.ofertasdahora.config;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Properties;

/** Envio de e-mail por SMTP (Gmail com senha de app, Outlook...), configurado em Configurações ou no .env. */
@Service
public class Email {
    private final Configuracoes cfg;

    public Email(Configuracoes cfg) { this.cfg = cfg; }

    public boolean configurado() { return cfg.tem("SMTP_HOST", "SMTP_USER", "SMTP_PASS"); }

    private JavaMailSenderImpl transporte() {
        if (!configurado()) throw new IllegalStateException("E-mail não configurado: preencha o SMTP em Configurações.");
        int porta;
        try { porta = Integer.parseInt(cfg.get("SMTP_PORT")); } catch (Exception e) { porta = 587; }
        JavaMailSenderImpl s = new JavaMailSenderImpl();
        s.setHost(cfg.get("SMTP_HOST"));
        s.setPort(porta);
        s.setUsername(cfg.get("SMTP_USER"));
        s.setPassword(cfg.get("SMTP_PASS"));
        s.setDefaultEncoding("UTF-8");
        Properties p = s.getJavaMailProperties();
        p.put("mail.smtp.auth", "true");
        p.put("mail.smtp.connectiontimeout", "15000");
        p.put("mail.smtp.timeout", "20000");
        if (porta == 465) p.put("mail.smtp.ssl.enable", "true");
        else p.put("mail.smtp.starttls.enable", "true");
        return s;
    }

    private static String escapa(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    public void envia(String para, String assunto, String texto, String html) {
        try {
            JavaMailSenderImpl t = transporte();
            MimeMessage msg = t.createMimeMessage();
            MimeMessageHelper h = new MimeMessageHelper(msg, true, StandardCharsets.UTF_8.name());
            String de = cfg.get("SMTP_FROM");
            if (de == null) de = cfg.get("SMTP_USER");
            if (de.contains("<")) h.setFrom(new InternetAddress(de));
            else h.setFrom(new InternetAddress(de, "Robô de Ofertas 2.0", "UTF-8"));
            h.setTo(para);
            h.setSubject(assunto);
            h.setText(texto, html != null ? html : "<pre style=\"font:15px system-ui\">" + escapa(texto) + "</pre>");
            t.send(msg);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage() == null ? "Falha ao enviar e-mail." : e.getMessage(), e);
        }
    }

    public void envia(String para, String assunto, String texto) { envia(para, assunto, texto, null); }

    public void enviaCodigoDeSenha(String para, String codigo, int minutos) {
        String texto = String.join("\n",
                "Recebemos um pedido para trocar a senha da sua conta Robô de Ofertas 2.0.", "",
                "Seu código: " + codigo, "",
                "Ele vale por " + minutos + " minutos. Se não foi você, ignore este e-mail: nada muda.");
        String html = """
                <div style="font-family:system-ui,Segoe UI,sans-serif;max-width:480px;margin:auto;padding:24px;color:#222">
                  <h2 style="margin:0 0 12px">Trocar senha · Robô de Ofertas 2.0</h2>
                  <p>Recebemos um pedido para trocar a senha da sua conta.</p>
                  <p style="margin:20px 0">Seu código:</p>
                  <div style="font-size:34px;font-weight:800;letter-spacing:8px;background:#f3f4f6;border-radius:12px;padding:16px;text-align:center">%s</div>
                  <p style="color:#666;margin-top:20px">Vale por %d minutos. Se não foi você, ignore este e-mail: nada muda.</p>
                </div>""".formatted(codigo, minutos);
        envia(para, "Seu código para trocar a senha: " + codigo, texto, html);
    }
}
