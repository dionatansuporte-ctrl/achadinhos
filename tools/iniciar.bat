@echo off
chcp 65001 >nul
REM Robo das Ofertas (Java) - sobe tudo pelo achadinho\OfertasDaHora.exe: sem janela preta, so um icone perto
REM do relogio. Ele liga o PostgreSQL, sobe o sistema (painel em http://127.0.0.1:3333) e o religa se cair.
REM Uso: iniciar.bat [oculto]   - "oculto" (inicio automatico) e igual: o exe nunca abre janela.
setlocal
for %%I in ("%~dp0..") do set "ROOT=%%~fI"
set "APP=%ROOT%\achadinho"
if not exist "%APP%\ferramentas\jdk25\bin\javaw.exe" (echo   ERRO: falta achadinho\ferramentas\jdk25. Use a opcao 10 do menu. & exit /b 2)
if not exist "%ROOT%\logs" mkdir "%ROOT%\logs"

if not exist "%APP%\alvo\achadinho.jar" (
  echo   Primeira vez: compilando o programa...
  call "%APP%\compilar.bat" || exit /b 1
)
if not exist "%APP%\OfertasDaHora.exe" call "%APP%\compilar.bat"

REM Se ja estiver rodando, o proprio exe so abre o painel (nao sobe duas vezes).
del "%APP%\dados\PARADO" >nul 2>&1
start "" "%APP%\OfertasDaHora.exe"
echo   Robo das Ofertas subindo (icone perto do relogio). Painel: http://127.0.0.1:3333   (log em logs\java.log)
exit /b 0
