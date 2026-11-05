// OfertasDaHora.exe - abre o Robo das Ofertas sem nenhuma janela preta (pedido do usuario em 2026-11-05).
// So chama o Java desta pasta (ferramentas\jdk25\bin\javaw.exe) com o vigia (br.ofertasdahora.Lancador), que fica
// como icone perto do relogio, liga o PostgreSQL e o sistema e religa o sistema se ele cair.
// Compilado pelo compilar.bat com o csc.exe que ja vem no Windows (.NET Framework 4); nao precisa instalar nada.
using System;
using System.Diagnostics;
using System.IO;
using System.Windows.Forms;

static class OfertasDaHora
{
    [STAThread]
    static int Main(string[] args)
    {
        string pasta = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\');
        string javaw = Path.Combine(pasta, @"ferramentas\jdk25\bin\javaw.exe");
        string jar = Path.Combine(pasta, @"alvo\achadinho.jar");
        if (!File.Exists(javaw) || !File.Exists(jar))
        {
            MessageBox.Show("Falta o Java ou o programa compilado.\n\nUse o OfertasDaHora.bat, opcao 10 (Configurar este computador) e depois a opcao 9 (Recompilar).",
                "Robo das Ofertas", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 2;
        }
        // O vigia so cuida do icone e de religar o sistema: pouca memoria basta.
        string opcoes = "-Xms8m -Xmx40m -Xss256k -XX:+UseSerialGC -XX:TieredStopAtLevel=1"
            + " -XX:MaxMetaspaceSize=48m -XX:ReservedCodeCacheSize=16m"
            + " \"-Dachadinho.raiz=" + pasta + "\" -jar \"" + jar + "\"";
        ProcessStartInfo p = new ProcessStartInfo(javaw, opcoes);
        p.UseShellExecute = false;
        p.CreateNoWindow = true;
        p.WorkingDirectory = pasta;
        Process.Start(p);
        return 0;
    }
}
