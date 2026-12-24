package br.ofertasdahora.ofertas;

import br.ofertasdahora.cupons.Cupons;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Busca;
import br.ofertasdahora.lojas.FiltroTermo;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.lojas.TituloChave;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Executa uma automação: escolhe produtos, monta a mensagem e coloca os envios na fila.
 * Repetição (qualquer automação do usuário, por grupo): mesmo anúncio só volta depois de repeatAfterDays (padrão 3;
 * 0 = nunca); mesmo modelo em outro anúncio só volta depois de 2 h e com preço diferente; dois produtos do mesmo tipo
 * não saem na mesma rodada nem em menos de 2 h enquanto houver outra coisa (só ordem, não bloqueia).
 * Novos primeiro; repetidos completam a cota; sem nada, reenvia o mais antigo para não ficar sem envio.
 */
@Service
public class Automacoes {
    private static final int MAX_PAGINAS = 5;
    /** Sem nada novo: quantas listas de termos a mais (próximos blocos do rodízio) e páginas em cada uma. */
    private static final int LISTAS_EXTRAS = 3, PAGINAS_LISTA_EXTRA = 2;
    /** Repetição para cobrir a falta: o produto precisa ter saído no grupo há pelo menos 6 h. */
    private static final long REPETIR_FALTA_MS = 6 * 3_600_000L;
    /** Ofertas guardadas conferidas na loja por rodada (cada uma é uma consulta; o Mercado Livre espera 1,5 s entre elas). */
    private static final int MAX_CONFERIR = 4;
    /** Automação com mais de uma loja: a loja sem sair por ela há este tempo ganha uma vaga na rodada. */
    private static final long LOJA_ATRASADA_MS = 60 * 60_000L;
    public static final int REPETIR_APOS_DIAS = 3;
    private static final long MODELO_MS = 2 * 3_600_000L;
    private static final long TIPO_MS = 2 * 3_600_000L;
    private static final long DIA = 86_400_000L;

    private final Db db;
    private final Busca busca;
    private final Cupons cupons;
    private final Limpeza limpeza;
    private final Map<String, Object> travas = new ConcurrentHashMap<>();

    public Automacoes(Db db, Busca busca, Cupons cupons, Limpeza limpeza) {
        this.db = db; this.busca = busca; this.cupons = cupons; this.limpeza = limpeza;
    }

    public record Resultado(int jobs, int products, int skipped, String message) {}

    /** Um envio já feito (ou na fila) para um grupo. t = Long.MAX_VALUE quando ainda está na fila. */
    private record Enviado(List<String> words, String head, String key, long t, Double price, List<String> listing) {}
    private record Tipo(List<String> words, String head) {}

    private static Tipo tipoDe(Object title) { String s = title == null ? "" : String.valueOf(title); return new Tipo(TituloChave.palavras(s), TituloChave.cabeca(s)); }

    private static boolean mesmoTipo(Tipo a, Tipo b) {
        if (a.words.size() < 2 || b.words.size() < 2) return false;
        double ov = TituloChave.sobreposicao(a.words, b.words);
        return ov >= TituloChave.MESMO_TIPO || (!a.head.isEmpty() && a.head.equals(b.head) && ov >= 0.25);
    }

    private static boolean mesmoPreco(Double a, Double b) { return a != null && b != null && Math.abs(a - b) < 0.005; }

    /** Uma rodada por automação de cada vez: "Testar 1 envio" junto com o agendador enfileirava em dobro. */
    public Resultado roda(String automationId, boolean agendador, Integer perRun) {
        Object trava = travas.computeIfAbsent(automationId, k -> new Object());
        synchronized (trava) { return rodaAgora(automationId, agendador, perRun); }
    }

    private Resultado rodaAgora(String automationId, boolean agendador, Integer perRunOpt) {
        Map<String, Object> a = db.um("SELECT * FROM \"Automation\" WHERE id = :p0", automationId).orElseThrow(() -> new IllegalStateException("Automação não encontrada."));
        String userId = (String) a.get("userId");
        Map<String, Object> schedule = Texto.mapa(a.get("scheduleJson"));
        Map<String, Object> rules = Texto.mapa(a.get("rulesJson"));
        List<String> picked = Texto.listaTexto(schedule.get("channelIds"));
        // Canal do Telegram "automático" (configJson.allAutomations) recebe as ofertas de TODAS as automações.
        List<Map<String, Object>> channels = picked.isEmpty()
                ? db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND enabled", userId)
                : db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND enabled AND (id IN (:p1) OR (type = 'TELEGRAM' AND (\"configJson\"->>'allAutomations') = 'true'))", userId, picked);
        if (channels.isEmpty()) throw new IllegalStateException(picked.isEmpty() ? "Cadastre ao menos um canal." : "Os canais escolhidos nesta automação estão pausados ou foram excluídos.");
        List<String> channelIds = channels.stream().map(c -> (String) c.get("id")).toList();

        Double rad = Texto.numero(schedule.get("repeatAfterDays"));
        int repeatAfterDays = rad != null && rad >= 0 ? rad.intValue() : REPETIR_APOS_DIAS;
        long repeatAfterMs = repeatAfterDays * DIA;
        long now = System.currentTimeMillis();

        // Histórico que pode bloquear: na fila, ou criado dentro da janela (mínimo 30 dias para "novos primeiro" valer).
        Long historyMs = repeatAfterDays == 0 ? null : Math.max(repeatAfterMs, 30 * DIA);
        String sql = "SELECT j.\"productId\", j.\"channelId\", j.status, j.\"sentAt\", j.\"createdAt\", j.\"payloadJson\", p.\"externalId\", p.\"productUrl\", p.title, p.price "
                + "FROM \"PromotionJob\" j LEFT JOIN \"Product\" p ON p.id = j.\"productId\" WHERE j.\"channelId\" IN (:p0) AND j.status IN ('PENDING','PROCESSING','SENT')";
        List<Map<String, Object>> sentRows = historyMs == null ? db.lista(sql, channelIds)
                : db.lista(sql + " AND (j.status IN ('PENDING','PROCESSING') OR j.\"createdAt\" >= :p1)", channelIds, Instant.ofEpochMilli(now - historyMs));

        Map<String, Long> lastSent = new HashMap<>();
        Map<String, List<Enviado>> titleHist = new HashMap<>();
        class H {
            List<String> listingKeys(Map<String, Object> p, String channelId) {
                List<String> k = new ArrayList<>();
                if (p.get("id") != null) k.add("p:" + p.get("id") + ":" + channelId);
                if (p.get("externalId") != null) k.add("x:" + p.get("externalId") + ":" + channelId);
                if (p.get("productUrl") != null) k.add("u:" + p.get("productUrl") + ":" + channelId);
                return k;
            }
            void remember(Map<String, Object> p, String channelId, long t) {
                List<String> listing = listingKeys(p, channelId);
                for (String k : listing) lastSent.merge(k, t, Math::max);
                List<String> words = TituloChave.palavras(Texto.str(p.get("title")));
                if (words.isEmpty()) return;
                titleHist.computeIfAbsent(channelId, k -> new ArrayList<>()).add(new Enviado(words, TituloChave.cabeca(Texto.str(p.get("title"))), String.join(" ", words), t, Texto.numero(p.get("price")), listing));
            }
            Long lastListing(Map<String, Object> p, String channelId) {
                Long t = null;
                for (String k : listingKeys(p, channelId)) { Long v = lastSent.get(k); if (v != null && (t == null || v > t)) t = v; }
                return t;
            }
            Enviado lastModel(Map<String, Object> p, String channelId) {
                List<String> words = TituloChave.palavras(Texto.str(p.get("title")));
                if (words.isEmpty()) return null;
                String key = String.join(" ", words);
                List<String> mine = listingKeys(p, channelId);
                Enviado best = null;
                for (Enviado h : titleHist.getOrDefault(channelId, List.of())) {
                    if (best != null && h.t <= best.t) continue; // só interessa o mais recente (e poupa a comparação)
                    boolean same = h.key.equals(key) || (words.size() >= 3 && h.words.size() >= 3 && TituloChave.similaridade(words, h.words) >= TituloChave.MESMO_MODELO);
                    if (!same) continue;
                    boolean meu = false;
                    for (String k : h.listing) if (mine.contains(k)) { meu = true; break; }
                    if (!meu) best = h;
                }
                return best;
            }
            Long lastSentAt(Map<String, Object> p, String channelId) {
                Long a = lastListing(p, channelId);
                Enviado m = lastModel(p, channelId);
                Long b = m == null ? null : m.t;
                if (a == null) return b;
                if (b == null) return a;
                return Math.max(a, b);
            }
            boolean blockedAt(Long t) {
                if (t == null) return false;
                if (t == Long.MAX_VALUE || repeatAfterDays == 0) return true;
                return now - t < repeatAfterMs;
            }
            boolean blockedListing(Map<String, Object> p, String c) { return blockedAt(lastListing(p, c)); }
            boolean blockedModel(Map<String, Object> p, String c) {
                Enviado h = lastModel(p, c);
                if (h == null) return false;
                if (h.t == Long.MAX_VALUE || now - h.t < MODELO_MS) return true;
                return mesmoPreco(h.price, Texto.numero(p.get("price")));
            }
            boolean alreadySent(Map<String, Object> p, String c) { return blockedListing(p, c) || blockedModel(p, c); }
            List<Map<String, Object>> pendingChannels(Map<String, Object> p) { return channels.stream().filter(c -> !alreadySent(p, (String) c.get("id"))).toList(); }
            boolean blockedOnlyByModel(Map<String, Object> p) { return channels.stream().anyMatch(c -> !blockedListing(p, (String) c.get("id")) && blockedModel(p, (String) c.get("id"))); }
            boolean isRepeat(Map<String, Object> p) { return pendingChannels(p).stream().allMatch(c -> lastSentAt(p, (String) c.get("id")) != null); }
            long oldestSend(Map<String, Object> p) { long m = Long.MAX_VALUE; for (Map<String, Object> c : pendingChannels(p)) { Long t = lastSentAt(p, (String) c.get("id")); m = Math.min(m, t == null ? 0 : t); } return m; }
            List<Map<String, Object>> sentChannels(Map<String, Object> p) { return channels.stream().filter(c -> { Long t = lastSentAt(p, (String) c.get("id")); return t != null && t != Long.MAX_VALUE; }).toList(); }
        }
        H h = new H();
        for (Map<String, Object> r : sentRows) {
            long t = "SENT".equals(r.get("status")) ? ((Instant) (r.get("sentAt") != null ? r.get("sentAt") : r.get("createdAt"))).toEpochMilli() : Long.MAX_VALUE;
            Map<String, Object> payload = Texto.mapa(r.get("payloadJson"));
            Map<String, Object> p = new HashMap<>();
            p.put("id", r.get("productId")); p.put("externalId", r.get("externalId")); p.put("productUrl", r.get("productUrl"));
            p.put("title", r.get("title") != null ? r.get("title") : payload.get("title"));
            p.put("price", payload.get("price") != null ? payload.get("price") : r.get("price"));
            h.remember(p, (String) r.get("channelId"), t);
        }

        // Variedade: só os grupos escolhidos na automação (o Telegram automático recebe de todas e deixaria tudo "repetido").
        List<Map<String, Object>> varietyChannels = picked.isEmpty() ? channels : channels.stream().filter(c -> picked.contains((String) c.get("id"))).toList();
        Map<String, List<Tipo>> chosenKinds = new HashMap<>();
        int[] heldForVariety = {0}, fillers = {0};
        java.util.function.BiPredicate<Tipo, String> sameKindRecently = (k, channelId) -> {
            if (chosenKinds.getOrDefault(channelId, List.of()).stream().anyMatch(c -> mesmoTipo(k, c))) return true;
            return titleHist.getOrDefault(channelId, List.of()).stream().anyMatch(x -> (x.t == Long.MAX_VALUE || now - x.t < TIPO_MS) && mesmoTipo(k, new Tipo(x.words, x.head)));
        };
        java.util.function.BiFunction<List<Map<String, Object>>, Integer, List<Map<String, Object>>> pickVaried = (list, n) -> {
            List<Map<String, Object>> out = new ArrayList<>(), rest = new ArrayList<>();
            for (Map<String, Object> p : list) {
                if (out.size() >= n) break;
                Tipo k = tipoDe(p.get("title"));
                if (varietyChannels.stream().anyMatch(c -> sameKindRecently.test(k, (String) c.get("id")))) { rest.add(p); continue; }
                out.add(p);
                for (Map<String, Object> c : varietyChannels) chosenKinds.computeIfAbsent((String) c.get("id"), x -> new ArrayList<>()).add(k);
            }
            List<Map<String, Object>> extra = rest.subList(0, Math.min(rest.size(), n - out.size()));
            fillers[0] += extra.size();
            heldForVariety[0] += rest.size() - extra.size();
            out.addAll(extra);
            return out;
        };

        Integer perRun = perRunOpt != null ? perRunOpt : agendador ? (Texto.positivo(schedule.get("perRun")) == null ? 1 : Texto.positivo(schedule.get("perRun")).intValue()) : null;
        int wanted = perRun == null ? Integer.MAX_VALUE : perRun;

        List<Map<String, Object>> fresh = new ArrayList<>(), repeats = new ArrayList<>(), recent = new ArrayList<>();
        int[] skipped = {0}, skippedModel = {0};
        // Regras em vigor na busca: trocam para "qualquer loja" quando a Shopee cobre o Mercado Livre (ver abaixo).
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> regrasBusca = new java.util.concurrent.atomic.AtomicReference<>(rules);
        java.util.function.Consumer<Map<String, Object>> consider = p -> {
            if (!passaRegras(p, regrasBusca.get())) return;
            if (h.pendingChannels(p).isEmpty()) { skipped[0]++; if (h.blockedOnlyByModel(p)) skippedModel[0]++; recent.add(p); return; }
            (h.isRepeat(p) ? repeats : fresh).add(p);
        };
        java.util.function.Supplier<String> modelNote = () -> skippedModel[0] > 0 ? " (" + skippedModel[0] + " do mesmo modelo em outro anúncio: menos de 2 h ou mesmo preço)" : "";

        RuntimeException[] erroBusca = {null};
        if (Busca.temBusca(rules)) {
            Set<String> seen = new HashSet<>();
            Map<String, Object> rule = new HashMap<>(Texto.mapa(rules.get("shopeeSearch")));
            Double minDiscount = Texto.numero(rules.get("minDiscount"));
            if (minDiscount != null) rule.put("minDiscount", minDiscount.intValue()); else rule.remove("minDiscount");
            // Rodízio de termos: o nº de rodadas anteriores diz qual bloco de termos usar agora.
            int cursor = limpeza.rodadas(automationId);
            rule.put("keywordCursor", cursor);
            for (int page = 1; page <= MAX_PAGINAS && fresh.stream().filter(Automacoes::temDesconto).count() < wanted; page++) {
                List<Map<String, Object>> found;
                try { found = busca.sincroniza(userId, rule, (String) a.get("listId"), page); }
                catch (RuntimeException e) {
                    // A busca falhou (ex.: Mercado Livre bloqueou o preço): não derruba a rodada; mais abaixo saem de novo
                    // as ofertas já enviadas da lista. Sem nenhuma para reenviar, o erro sobe.
                    log(automationId, "SEARCH", "ERROR", Busca.nomeLojas(rule) + ": " + e.getMessage());
                    erroBusca[0] = e;
                    break;
                }
                if (found.isEmpty()) break;
                List<Map<String, Object>> novos = found.stream().filter(p -> seen.add((String) p.get("id"))).toList();
                if (novos.isEmpty()) break;
                novos.forEach(consider);
            }
            // Mercado Livre sem busca (token recusado, preço bloqueado...): enquanto durar, a automação que é só do
            // Mercado Livre busca os mesmos termos na Shopee, com preço e desconto de agora (pedido do usuário em
            // 2026-12-08). Nada muda no cadastro: quando a busca do Mercado Livre voltar, ela volta sozinha.
            if (erroBusca[0] != null && !Busca.lojas(rule).contains("SHOPEE") && !Busca.termos(rule).isEmpty()) {
                String lojaFora = Busca.nomeLojas(rule);
                rule.put("marketplace", "SHOPEE");
                rule.remove("marketplaces");
                rule.remove("categoryId"); // a categoria é da outra loja
                Map<String, Object> qualquerLoja = new HashMap<>(rules);
                qualquerLoja.remove("marketplace");
                regrasBusca.set(qualquerLoja);
                try {
                    for (int page = 1; page <= MAX_PAGINAS && fresh.stream().filter(Automacoes::temDesconto).count() < wanted; page++) {
                        List<Map<String, Object>> found = busca.sincroniza(userId, rule, (String) a.get("listId"), page);
                        if (found.isEmpty()) break;
                        List<Map<String, Object>> novos = found.stream().filter(p -> seen.add((String) p.get("id"))).toList();
                        if (novos.isEmpty()) break;
                        novos.forEach(consider);
                    }
                    log(automationId, "SEARCH", "OK", lojaFora + " sem busca: ofertas da Shopee no lugar, com os mesmos termos.");
                    erroBusca[0] = null;
                } catch (RuntimeException e) {
                    // A Shopee também falhou: fica o erro do Mercado Livre e saem as ofertas guardadas, como antes.
                    log(automationId, "SEARCH", "ERROR", "Shopee (no lugar de " + lojaFora + "): " + e.getMessage());
                }
            }
            // Nada novo nesta lista de termos (pedido do usuário em 2026-12-06): antes de repetir, busca uma lista
            // nova de ofertas nos próximos blocos do rodízio. Erro aqui não derruba a rodada (a 1ª busca já valeu).
            int listasExtras = 0;
            Busca.Janela jan = Busca.janela(rule);
            if (jan.total() > jan.size()) {
                int maxListas = Math.min(LISTAS_EXTRAS, (int) Math.ceil(jan.total() / (double) jan.size()) - 1);
                for (int w = 1; w <= maxListas && fresh.size() + repeats.size() < wanted; w++) {
                    Map<String, Object> outra = new HashMap<>(rule);
                    outra.put("keywordCursor", cursor + w);
                    listasExtras++;
                    for (int page = 1; page <= PAGINAS_LISTA_EXTRA && fresh.size() + repeats.size() < wanted; page++) {
                        List<Map<String, Object>> found;
                        try { found = busca.sincroniza(userId, outra, (String) a.get("listId"), page); }
                        catch (RuntimeException e) { break; }
                        if (found.isEmpty()) break;
                        List<Map<String, Object>> novos = found.stream().filter(p -> seen.add((String) p.get("id"))).toList();
                        if (novos.isEmpty()) break;
                        novos.forEach(consider);
                    }
                }
            }
            log(automationId, "SEARCH", "OK", Busca.nomeLojas(rule) + ": " + fresh.size() + " produto(s) novos" + (repeats.isEmpty() ? "" : " + " + repeats.size() + " liberado(s) para repetir")
                    + " para \"" + Busca.descreve(rule) + "\"" + (listasExtras > 0 ? " + " + listasExtras + " lista(s) nova(s) de termos" : "")
                    + (skipped[0] > 0 ? ", " + skipped[0] + " já enviados ignorados" + modelNote.get() : "") + ".");
        } else {
            List<Map<String, Object>> products = a.get("listId") != null
                    ? db.lista("SELECT p.* FROM \"ListProduct\" lp JOIN \"Product\" p ON p.id = lp.\"productId\" WHERE lp.\"listId\" = :p0 AND p.active", a.get("listId"))
                    : db.lista("SELECT p.* FROM \"Product\" p JOIN \"AffiliateAccount\" acc ON acc.id = p.\"accountId\" WHERE acc.\"userId\" = :p0 AND p.active ORDER BY p.\"createdAt\" DESC", userId);
            products.forEach(consider);
        }

        repeats.sort(Comparator.comparingLong(h::oldestSend));
        // Melhores ofertas da hora (pedido do usuário em 2026-11-06): com desconto/promoção primeiro, novos e depois
        // repetidos; sem desconto só sai quando não há nenhum com desconto, para o grupo não ficar sem envio.
        List<Map<String, Object>> chosen = new ArrayList<>();
        Set<Map<String, Object>> forced = Collections.newSetFromMap(new IdentityHashMap<>());
        // Alternar as lojas (pedido do usuário em 2026-12-09): na automação com mais de uma loja, os novos do Mercado
        // Livre sempre ganhavam e a Shopee (só com repetidos) ficava horas sem sair. A loja que está há mais de 1 h
        // sem sair por esta automação ganha uma vaga: novo com desconto, depois repetido liberado, depois o que saiu
        // há mais de 6 h (a mesma regra de "repetir para cobrir a falta").
        String lojaAlternada = null;
        if (agendador && wanted != Integer.MAX_VALUE && Busca.temBusca(rules)) {
            List<String> lojasBusca = Busca.lojas(Texto.mapa(rules.get("shopeeSearch")));
            if (lojasBusca.size() > 1) {
                Map<String, Long> ultLoja = new HashMap<>();
                for (Map<String, Object> x : db.lista("""
                        SELECT p.marketplace AS loja, max(coalesce(j."sentAt", j."createdAt")) AS ult FROM "PromotionJob" j JOIN "Product" p ON p.id = j."productId"
                        WHERE j."automationId" = :p0 AND j.status IN ('SENT','PENDING','PROCESSING') AND j."createdAt" >= :p1 GROUP BY p.marketplace
                        """, automationId, Instant.ofEpochMilli(now - 7 * DIA)))
                    if (x.get("ult") instanceof Instant t) ultLoja.put(String.valueOf(x.get("loja")), t.toEpochMilli());
                long maisRecente = ultLoja.values().stream().mapToLong(Long::longValue).max().orElse(0);
                List<String> atrasadas = lojasBusca.stream()
                        .filter(l -> now - ultLoja.getOrDefault(l, 0L) >= LOJA_ATRASADA_MS && ultLoja.getOrDefault(l, 0L) < maisRecente)
                        .sorted(Comparator.comparingLong(l -> ultLoja.getOrDefault(l, 0L))).toList();
                for (String loja : atrasadas) {
                    java.util.function.Predicate<Map<String, Object>> daLoja = p -> loja.equals(Texto.str(p.get("marketplace")));
                    List<Map<String, Object>> pega = pickVaried.apply(fresh.stream().filter(daLoja).filter(Automacoes::temDesconto).toList(), 1);
                    if (pega.isEmpty()) pega = pickVaried.apply(repeats.stream().filter(daLoja).filter(Automacoes::temDesconto).toList(), 1);
                    if (pega.isEmpty()) {
                        Map<Map<String, Object>, Long> ultAny = new IdentityHashMap<>();
                        for (Map<String, Object> p : recent) {
                            if (!daLoja.test(p) || !temDesconto(p)) continue;
                            List<Map<String, Object>> sc = h.sentChannels(p);
                            if (sc.isEmpty()) continue;
                            long t = sc.stream().mapToLong(c -> h.lastSentAt(p, (String) c.get("id"))).max().orElse(0);
                            if (now - t >= REPETIR_FALTA_MS) ultAny.put(p, t);
                        }
                        Optional<Map<String, Object>> velho = ultAny.keySet().stream().min(Comparator.comparingLong(ultAny::get));
                        if (velho.isPresent()) { forced.add(velho.get()); pega = List.of(velho.get()); }
                    }
                    if (pega.isEmpty()) continue;
                    chosen.add(pega.get(0));
                    fresh.remove(pega.get(0)); repeats.remove(pega.get(0));
                    lojaAlternada = loja;
                    break;
                }
            }
        }
        for (List<Map<String, Object>> fonte : List.of(
                fresh.stream().filter(Automacoes::temDesconto).toList(), repeats.stream().filter(Automacoes::temDesconto).toList(),
                fresh.stream().filter(p -> !temDesconto(p)).toList(), repeats.stream().filter(p -> !temDesconto(p)).toList())) {
            if (chosen.size() >= wanted) break;
            chosen.addAll(pickVaried.apply(fonte, wanted - chosen.size()));
        }
        boolean alternouForcado = !forced.isEmpty();
        // Sem nada novo nem nas listas extras: repete o enviado há mais tempo (com os dados da busca de agora) para o
        // grupo não ficar sem oferta. Vale também com "Nunca repetir" (pedido do usuário em 2026-12-06), mas nada
        // enviado há menos de 6 h volta, para o grupo não ver a mesma oferta seguida.
        if (chosen.isEmpty()) {
            // O último envio de cada produto é calculado UMA vez: dentro da ordenação ele era refeito a cada comparação
            // (histórico inteiro do grupo), a rodada levava minutos e segurava as outras automações na fila do agendador.
            Map<Map<String, Object>, Long> lastAny = new IdentityHashMap<>();
            for (Map<String, Object> p : recent) {
                List<Map<String, Object>> sc = h.sentChannels(p);
                if (sc.isEmpty()) continue;
                long t = sc.stream().mapToLong(c -> h.lastSentAt(p, (String) c.get("id"))).max().orElse(0);
                if (now - t >= REPETIR_FALTA_MS) lastAny.put(p, t);
            }
            recent.stream().filter(lastAny::containsKey)
                    .sorted(Comparator.comparing((Map<String, Object> p) -> !temDesconto(p)).thenComparingLong(lastAny::get))
                    .limit(perRun == null ? 1 : perRun).forEach(p -> { forced.add(p); chosen.add(p); });
        }
        // A busca não trouxe nada (loja fora do ar ou, desde 23/11/2026, Mercado Livre sem preço): saem de novo as
        // ofertas já enviadas, guardadas na lista da automação (pedido do usuário em 2026-12-06, "em todos os
        // grupos"). Uma por vez, a que saiu há mais tempo primeiro; nada enviado no grupo há menos de 6 h.
        // Desde 2026-12-24 cada uma é conferida na loja antes (ver abaixo).
        Map<Map<String, Object>, List<Map<String, Object>>> destinoGuardado = new IdentityHashMap<>();
        String conferNote = "";
        if (chosen.isEmpty() && a.get("listId") != null) {
            List<Map<String, Object>> guardados = db.lista("SELECT p.* FROM \"ListProduct\" lp JOIN \"Product\" p ON p.id = lp.\"productId\" WHERE lp.\"listId\" = :p0 AND p.active AND p.price IS NOT NULL AND p.\"affiliateUrl\" IS NOT NULL ORDER BY p.\"updatedAt\" DESC LIMIT 3000", a.get("listId"));
            // Grupos livres e último envio de cada produto calculados UMA vez (ver comentário acima: refeito a cada
            // comparação da ordenação, esse passo levava de 3 a 6 minutos por automação do Mercado Livre).
            Map<Map<String, Object>, List<Map<String, Object>>> livres = new IdentityHashMap<>();
            Map<Map<String, Object>, Long> ultimo = new IdentityHashMap<>();
            List<Map<String, Object>> candidatos = new ArrayList<>();
            // Só ofertas do tema da automação (2026-12-09): a vitrine do Mercado Livre gravou ofertas genéricas nas
            // listas de todos os grupos, e daqui elas voltariam a sair no grupo errado.
            List<String> termosTema = Busca.termos(Texto.mapa(rules.get("shopeeSearch")));
            boolean kidOk = FiltroTermo.temaInfantil(termosTema);
            for (Map<String, Object> p : guardados) {
                if (!passaRegras(p, rules)) continue;
                if (!FiltroTermo.doTema(Texto.str(p.get("title")), termosTema, kidOk)) continue;
                List<Map<String, Object>> livre = new ArrayList<>();
                long ult = 0;
                for (Map<String, Object> c : channels) {
                    Long t = h.lastSentAt(p, (String) c.get("id"));
                    if (t == null || (t != Long.MAX_VALUE && now - t >= REPETIR_FALTA_MS)) livre.add(c);
                    if (t != null) ult = Math.max(ult, t);
                }
                if (livre.isEmpty()) continue;
                livres.put(p, livre); ultimo.put(p, ult); candidatos.add(p);
            }
            List<Map<String, Object>> ordem = candidatos.stream()
                    .sorted(Comparator.comparing((Map<String, Object> p) -> !temDesconto(p)).thenComparingLong(ultimo::get)).toList();
            // Confere na loja antes de reenviar (pedido do usuário em 2026-12-24): só sai o que ainda está à venda, com
            // o preço e o desconto de agora. Esgotado/removido sai da lista ativa; sem desconto agora fica de fora.
            // Se não der para conferir (loja fora, Mercado Livre pediu verificação...), vale o comportamento antigo
            // (preço da última consulta) para o grupo não ficar sem envio.
            int quer = perRun == null ? 1 : perRun, conferidos = 0, fora = 0, naoAchou = 0, semDesc = 0, aVenda = 0;
            List<Map<String, Object>> semConfirmar = new ArrayList<>();
            String motivoSemConfirmar = null;
            for (Map<String, Object> p : ordem) {
                if (chosen.size() >= quer || conferidos >= MAX_CONFERIR) break;
                if (busca.pulada(p)) continue;
                conferidos++;
                Busca.Conferencia cf = busca.confere(p);
                switch (cf.situacao()) {
                    case DISPONIVEL -> {
                        if (!temDesconto(cf.produto())) { semDesc++; continue; }
                        Map<String, Object> atual = cf.produto();
                        destinoGuardado.put(atual, livres.get(p)); forced.add(atual); chosen.add(atual); aVenda++;
                    }
                    case INDISPONIVEL -> fora++;
                    case NAO_ACHADA -> naoAchou++;
                    case SEM_CONFIRMAR -> { semConfirmar.add(p); if (motivoSemConfirmar == null) motivoSemConfirmar = cf.motivo(); }
                }
            }
            for (Map<String, Object> p : semConfirmar) {
                if (chosen.size() >= quer) break;
                destinoGuardado.put(p, livres.get(p)); forced.add(p); chosen.add(p);
            }
            if (conferidos > 0) {
                conferNote = " Conferidas na loja: " + conferidos + (aVenda > 0 ? ", " + aVenda + " ainda à venda (preço de agora)" : "")
                        + (fora > 0 ? ", " + fora + " esgotada(s)/fora do ar (saíram da lista)" : "")
                        + (naoAchou > 0 ? ", " + naoAchou + " não achada(s) na busca do Mercado Livre (puladas por 24 h)" : "") + (semDesc > 0 ? ", " + semDesc + " sem desconto agora (puladas)" : "")
                        + (!semConfirmar.isEmpty() ? ", " + semConfirmar.size() + " sem como conferir (" + Texto.corta(motivoSemConfirmar, 120) + ")" : "") + ".";
            }
        }
        if (chosen.isEmpty() && erroBusca[0] != null) throw erroBusca[0];
        int repeated = (int) chosen.stream().filter(h::isRepeat).count();
        List<Map<String, Object>> coupons = chosen.isEmpty() ? List.of() : cupons.paraProdutos(userId);
        int jobs = 0;
        boolean asCard = "card".equals(rules.get("messageFormat"));
        for (Map<String, Object> p : chosen) {
            Modelo.Produto offer = new Modelo.Produto();
            offer.title = Texto.str(p.get("title"));
            offer.price = Texto.numero(p.get("price")); offer.oldPrice = Texto.numero(p.get("oldPrice"));
            Double dp = Texto.positivo(p.get("discountPercent")); offer.discountPercent = dp == null ? null : dp.intValue();
            offer.couponText = p.get("couponText") != null ? Texto.str(p.get("couponText")) : Cupons.escolhe(coupons, Texto.str(p.get("marketplace")), offer.price);
            offer.affiliateUrl = Texto.str(p.get("affiliateUrl")); offer.marketplace = Texto.str(p.get("marketplace"));
            String template = Texto.vazio(Texto.str(a.get("template"))) ? Modelo.padrao() : Texto.str(a.get("template"));
            String text = Modelo.renderiza(template, offer);
            Map<String, Object> card = asCard ? Modelo.cartao(offer, Texto.str(p.get("imageUrl"))) : null;
            for (Map<String, Object> c : destinoGuardado.containsKey(p) ? destinoGuardado.get(p) : forced.contains(p) ? h.sentChannels(p) : h.pendingChannels(p)) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("title", p.get("title")); payload.put("text", text); payload.put("affiliateUrl", p.get("affiliateUrl")); payload.put("imageUrl", p.get("imageUrl"));
                payload.put("price", offer.price); // para a regra "mesmo modelo só volta com preço diferente"
                if (card != null) payload.put("card", card);
                db.insere("PromotionJob", ProdutosMapa.de("automationId", automationId, "productId", p.get("id"), "channelId", c.get("id"), "scheduledAt", Instant.now(), "status", "PENDING", "payloadJson", payload, "createdAt", Instant.now()));
                h.remember(p, (String) c.get("id"), Long.MAX_VALUE);
                jobs++;
            }
        }
        String repeatNote = repeatAfterDays > 0 ? "há menos de " + repeatAfterDays + " dia(s)" : "antes (repetição desligada)";
        String varietyNote = heldForVariety[0] > 0 ? " " + heldForVariety[0] + " produto(s) do mesmo tipo de algo enviado há menos de 2 h ficaram para depois." : "";
        String fillerNote = fillers[0] > 0 ? " " + fillers[0] + " produto(s) do mesmo tipo de algo recente saíram mesmo assim, por faltar variedade." : "";
        String altNote = lojaAlternada == null ? "" : " 1 oferta " + Lojas.da(lojaAlternada) + " entrou para alternar as lojas" + (alternouForcado ? " (repetida, saiu há mais de 6 h)" : "") + ".";
        String message = jobs > 0 && !forced.isEmpty() && !alternouForcado
                ? (destinoGuardado.isEmpty()
                    ? "Nada novo na busca: para não ficar sem envio, " + forced.size() + " produto(s) enviado(s) há mais tempo saíram de novo, com dados atualizados → " + jobs + " envio(s)."
                    : (erroBusca[0] != null ? "A busca falhou (" + erroBusca[0].getMessage() + ")" : "A busca não trouxe ofertas") + ": para não ficar sem envio, " + forced.size()
                      + " oferta(s) já enviada(s) antes saíram de novo → " + jobs + " envio(s)." + conferNote)
                : jobs > 0
                ? chosen.size() + " produto(s) → " + jobs + " envio(s) em " + channels.size() + " grupo(s)." + (repeated > 0 ? " " + repeated + " repetido(s) após " + repeatAfterDays + " dia(s), com dados atualizados." : "")
                  + (skipped[0] > 0 ? " " + skipped[0] + " produto(s) enviados " + repeatNote + " foram pulados" + modelNote.get() + "." : "") + varietyNote + fillerNote + altNote
                : skipped[0] > 0 ? "Nada novo: todos os " + skipped[0] + " produto(s) encontrados já foram enviados " + repeatNote + " para esses grupos" + modelNote.get() + "."
                : "Nenhum produto atende às regras desta automação.";
        log(automationId, agendador ? "RUN" : "GENERATE_JOBS", "OK", message);
        return new Resultado(jobs, chosen.size(), skipped[0], message);
    }

    /** Produto em promoção: tem % de desconto ou preço antigo maior que o atual. */
    static boolean temDesconto(Map<String, Object> p) {
        Double d = Texto.numero(p.get("discountPercent"));
        if (d != null && d > 0) return true;
        Double old = Texto.numero(p.get("oldPrice")), price = Texto.numero(p.get("price"));
        return old != null && price != null && old > price;
    }

    /** Regras simples da automação: loja, desconto mínimo, preço máximo, palavras no título. */
    static boolean passaRegras(Map<String, Object> p, Map<String, Object> rules) {
        String m = Texto.str(rules.get("marketplace"));
        if (m != null && !m.isEmpty() && !"TODOS".equals(m) && !m.equals(p.get("marketplace"))) return false;
        Double minDiscount = Texto.numero(rules.get("minDiscount"));
        Double disc = Texto.numero(p.get("discountPercent"));
        if (minDiscount != null && (disc == null ? 0 : disc) < minDiscount) return false;
        Double maxPrice = Texto.numero(rules.get("maxPrice"));
        Double price = Texto.numero(p.get("price"));
        if (maxPrice != null && price != null && price > maxPrice) return false;
        List<String> kws = Texto.listaTexto(rules.get("keywords"));
        if (!kws.isEmpty()) {
            String t = String.valueOf(p.get("title")).toLowerCase();
            if (kws.stream().noneMatch(k -> t.contains(k.toLowerCase()))) return false;
        }
        return true;
    }

    public void log(String automationId, String action, String status, String message) {
        db.insere("AutomationLog", ProdutosMapa.de("automationId", automationId, "action", action, "status", status, "message", message, "createdAt", Instant.now()));
    }

    /** Map com pares chave/valor aceitando null. */
    static final class ProdutosMapa {
        static Map<String, Object> de(Object... kv) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
            return m;
        }
    }
}
