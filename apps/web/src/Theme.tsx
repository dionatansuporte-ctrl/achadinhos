import React, { useState } from 'react';
import { Moon, Sun } from 'lucide-react';

/**
 * Tema claro ou escuro (pedido do usuário em 2026-12-08). A escolha fica no navegador (localStorage) e vale
 * para todas as telas; as cores de cada tema estão no fim do styles.css (html[data-theme=dark]).
 */
export type Tema = 'light' | 'dark';
const CHAVE = 'ofertasdahora_tema';

export function temaSalvo(): Tema {
  try { return localStorage.getItem(CHAVE) === 'dark' ? 'dark' : 'light'; } catch { return 'light'; }
}

export function aplicaTema(t: Tema) {
  document.documentElement.dataset.theme = t;
  document.querySelector('meta[name="color-scheme"]')?.setAttribute('content', t);
}

export function ThemeToggle({ className = 'top-btn' }: { className?: string }) {
  const [tema, setTema] = useState<Tema>(temaSalvo);
  const troca = () => {
    const novo: Tema = tema === 'dark' ? 'light' : 'dark';
    try { localStorage.setItem(CHAVE, novo); } catch { /* navegador sem armazenamento: vale só nesta aba */ }
    aplicaTema(novo);
    setTema(novo);
  };
  const rotulo = tema === 'dark' ? 'Mudar para o tema claro' : 'Mudar para o tema escuro';
  return <button type="button" className={className} onClick={troca} title={rotulo} aria-label={rotulo}>{tema === 'dark' ? <Sun size={24} /> : <Moon size={24} />}</button>;
}
