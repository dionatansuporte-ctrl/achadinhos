package br.ofertasdahora.envio;

import java.util.Map;

/**
 * Quem entrega uma mensagem num canal (WHATSAPP_GROUP, TELEGRAM, ...). Cada integração registra o seu.
 * Sem remetente para o tipo (ainda não conectado), a fila espera em vez de dar a oferta como perdida.
 */
public interface Remetente {
    /** Tipo de canal que este remetente atende (Channel.type). */
    String tipo();

    /**
     * Entrega. payload: title, text, affiliateUrl, imageUrl?, card? (url/title/description/imageUrl).
     * Lança {@link Desconectado} quando o serviço está fora (a fila espera e tenta de novo sem gastar tentativa).
     * Pode devolver dados extras para guardar no job (ex.: id da mensagem no Telegram).
     */
    Map<String, Object> envia(Map<String, Object> canal, Map<String, Object> payload, String jobId) throws Desconectado, Incerto;

    /** Serviço fora do ar (WhatsApp desconectado, Telegram sem resposta ANTES de enviar): não é culpa da oferta. */
    class Desconectado extends Exception {
        public Desconectado(String m) { super(m); }
    }

    /** O envio foi feito mas o serviço não confirmou a tempo: pode ter saído. A fila não tenta de novo (evita duplicar). */
    class Incerto extends Exception {
        public Incerto(String m) { super(m); }
    }
}
