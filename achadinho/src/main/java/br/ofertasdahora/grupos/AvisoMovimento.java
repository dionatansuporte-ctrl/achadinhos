package br.ofertasdahora.grupos;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.envio.AvisoZap;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.WhatsApp;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Entradas e saídas dos grupos no grupo de avisos (pedido do usuário em 2026-12-24). São 100 a 180 por dia, então
 * não vai uma mensagem por pessoa: a cada 30 min sai um resumo por grupo, com os números de quem entrou e de quem
 * saiu (até 8 por tipo; o resto vira "+N"). O grupo de avisos e os números do robô ficam de fora.
 * Só os grupos do usuário: cadastrados para envio ou em que um número dele é administrador (mesma regra do quadro
 * de Canais). Grupos de outras pessoas, em que o número só participa, não são avisados.
 */
@Service
public class AvisoMovimento {
    private static final int MAX_NUMEROS = 8;
    private static final DateTimeFormatter HORA = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("America/Sao_Paulo"));

    private record Linha(String groupId, String member, String kind) {}

    private final Db db;
    private final WhatsApp wa;
    private final AvisoZap aviso;
    private final List<Linha> pendentes = new ArrayList<>();
    /** O mesmo aviso chega para cada número nosso no grupo: chave grupo|membro|tipo|hora para contar uma vez só. */
    private final Set<String> vistos = ConcurrentHashMap.newKeySet();
    private Instant desde = Instant.now();

    public AvisoMovimento(Db db, WhatsApp wa, AvisoZap aviso) {
        this.db = db;
        this.wa = wa;
        this.aviso = aviso;
        wa.aoMovimentoDeGrupo(this::registra);
    }

    private void registra(WhatsApp.Movimento m) {
        if (!aviso.cadastrado()) return;
        if (!vistos.add(m.groupId() + "|" + m.member() + "|" + m.kind() + "|" + m.at().getEpochSecond())) return;
        if (wa.ehNosso(m.member())) return;
        String nome = wa.nomeGrupo(m.groupId());
        if (nome != null && Texto.fold(nome).contains("aviso")) return;
        synchronized (this) { pendentes.add(new Linha(m.groupId(), m.member(), m.kind())); }
    }

    @Scheduled(fixedDelay = 30 * 60_000L, initialDelay = 30 * 60_000L)
    public void resume() {
        // Lido antes de esvaziar a lista: se o banco falhar, nada se perde e sai no próximo resumo.
        Set<String> cadastrados = new HashSet<>();
        for (Map<String, Object> c : db.lista("SELECT destination FROM \"Channel\" WHERE type = 'WHATSAPP_GROUP'")) cadastrados.add(String.valueOf(c.get("destination")));
        List<Linha> lote;
        Instant de;
        synchronized (this) {
            de = desde;
            desde = Instant.now();
            lote = new ArrayList<>(pendentes);
            pendentes.clear();
        }
        if (vistos.size() > 20_000) vistos.clear();
        lote.removeIf(l -> !cadastrados.contains(l.groupId()) && !wa.somosAdmin(l.groupId()));
        if (lote.isEmpty()) return;

        Map<String, List<Linha>> porGrupo = new TreeMap<>(Comparator.comparing(g -> Texto.fold(nomeDe(g))));
        for (Linha l : lote) porGrupo.computeIfAbsent(l.groupId(), k -> new ArrayList<>()).add(l);
        long entraram = lote.stream().filter(l -> entrou(l.kind())).count(), sairam = lote.size() - entraram;

        StringBuilder sb = new StringBuilder("👥 *Movimento nos grupos* (" + HORA.format(de) + " às " + HORA.format(Instant.now()) + ")\n");
        sb.append("✅ ").append(entraram).append(entraram == 1 ? " entrou" : " entraram")
          .append("  ·  ❌ ").append(sairam).append(sairam == 1 ? " saiu" : " saíram").append("\n");
        porGrupo.forEach((g, ls) -> {
            sb.append("\n*").append(Texto.corta(nomeDe(g), 50)).append("*\n");
            List<Linha> in = ls.stream().filter(l -> entrou(l.kind())).toList();
            List<Linha> out = ls.stream().filter(l -> !entrou(l.kind())).toList();
            if (!in.isEmpty()) sb.append("✅ Entrou: ").append(numeros(in)).append("\n");
            if (!out.isEmpty()) sb.append("❌ Saiu: ").append(numeros(out)).append("\n");
        });
        aviso.mensagem(sb.toString().stripTrailing());
    }

    private static boolean entrou(String kind) { return "LINK".equals(kind) || "ADDED".equals(kind); }

    private String nomeDe(String groupId) {
        String n = wa.nomeGrupo(groupId);
        return n == null || n.isBlank() ? "Grupo" : n;
    }

    private String numeros(List<Linha> ls) {
        List<String> out = new ArrayList<>();
        int ocultos = 0;
        for (Linha l : ls) {
            if (out.size() >= MAX_NUMEROS) break;
            String t = l.member().endsWith("@s.whatsapp.net") ? l.member().split("@")[0].split(":")[0] : wa.telefoneDoMembro(l.member());
            String rotulo = "REMOVED".equals(l.kind()) ? " (removido)" : "ADDED".equals(l.kind()) ? " (adicionado)" : "";
            if (t == null) { ocultos++; continue; }
            out.add(formata(t) + rotulo);
        }
        int resto = ls.size() - out.size() - ocultos;
        String s = String.join(", ", out);
        if (ocultos > 0) s += (s.isEmpty() ? "" : ", ") + ocultos + " com número oculto";
        if (resto > 0) s += " e mais " + resto;
        return s;
    }

    /** 5544998415604 → (44) 99841-5604; 554498415604 → (44) 9841-5604; estrangeiro fica +DDI... */
    static String formata(String t) {
        String d = t.replaceAll("\\D", "");
        if (d.startsWith("55") && (d.length() == 12 || d.length() == 13)) {
            String ddd = d.substring(2, 4), num = d.substring(4);
            return "(" + ddd + ") " + num.substring(0, num.length() - 4) + "-" + num.substring(num.length() - 4);
        }
        return "+" + d;
    }
}
