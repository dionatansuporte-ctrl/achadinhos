package br.ofertasdahora.whatsapp;

import com.github.auties00.cobalt.client.linked.LinkedWhatsAppClient;
import com.github.auties00.cobalt.client.linked.WhatsAppLinkedClientErrorHandler;
import com.github.auties00.cobalt.client.linked.WhatsAppLinkedClientErrorResult;
import com.github.auties00.cobalt.exception.WhatsAppException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tratador de erros da biblioteca do WhatsApp. O padrão (toTerminal) imprimia a pilha inteira de cada erro:
 * um único aparelho com a chave do grupo dessincronizada ("Over 2000 messages into the future") gerou 5.395
 * pilhas em 2 dias e enchia o java.log. Aqui o mesmo erro (mesma mensagem) vira uma linha curta, no máximo
 * uma vez por hora, com a contagem dos que foram calados. A decisão continua a da biblioteca (toErrorResult),
 * igual ao padrão.
 */
final class WaErros implements WhatsAppLinkedClientErrorHandler {
    private static final Logger log = LoggerFactory.getLogger("whatsapp");
    private static final long INTERVALO_MS = 60 * 60 * 1000L;
    private static final int MAX_CHAVES = 500;

    private record Registro(long ultimoLog, AtomicInteger calados) { }

    private final String rotulo;
    private final Map<String, Registro> vistos = new ConcurrentHashMap<>();

    WaErros(String rotulo) { this.rotulo = rotulo; }

    @Override
    public WhatsAppLinkedClientErrorResult handleError(LinkedWhatsAppClient cliente, WhatsAppException e) {
        WhatsAppLinkedClientErrorResult r;
        try { r = e.toErrorResult(); } catch (RuntimeException x) { r = WhatsAppLinkedClientErrorResult.DISCARD; }
        try { registra(e, r); } catch (RuntimeException ignorado) { }
        return r;
    }

    private void registra(WhatsAppException e, WhatsAppLinkedClientErrorResult r) {
        String chave = e.getClass().getName() + "|" + e.getMessage();
        long agora = System.currentTimeMillis();
        if (vistos.size() > MAX_CHAVES) vistos.entrySet().removeIf(x -> agora - x.getValue().ultimoLog() > INTERVALO_MS);
        Registro reg = vistos.get(chave);
        if (reg != null && agora - reg.ultimoLog() < INTERVALO_MS) { reg.calados().incrementAndGet(); return; }
        int calados = reg == null ? 0 : reg.calados().get();
        vistos.put(chave, new Registro(agora, new AtomicInteger()));

        Throwable causa = e.getCause();
        String motivo = causa != null && causa.getMessage() != null ? " (" + causa.getMessage() + ")" : "";
        String repeticoes = calados > 0 ? " Repetiu mais " + calados + " vez(es) na última hora." : "";
        String texto = "[whatsapp" + rotulo + "] Erro da biblioteca: " + e.getMessage() + motivo + " → " + r + "." + repeticoes;
        // Erro que derruba ou desconecta merece a pilha completa (uma vez por hora); os de recebimento, só a linha.
        if (r == WhatsAppLinkedClientErrorResult.DISCARD) log.warn(texto);
        else log.warn(texto, e);
    }
}
