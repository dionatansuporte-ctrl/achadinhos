@echo off
chcp 65001 >nul
setlocal
title Robo das Ofertas
set "T=%~dp0tools"

REM Robo das Ofertas em Java (sem Node desde 2026-11-05). Os scripts de verdade ficam em tools\.
REM Atalhos por argumento (para atalhos do Windows, agendador ou arrastar um .zip):
REM   OfertasDaHora.bat iniciar [oculto] | parar | parar-tudo | reiniciar | backup [auto] | restaurar | mercadolivre | autostart | compilar
REM   OfertasDaHora.bat "C:\caminho\backup.zip"   -> restaura esse backup
if /i "%~1"=="iniciar"      call "%T%\iniciar.bat" %2 & goto :eof
if /i "%~1"=="parar"        call "%T%\parar.bat" & goto :eof
if /i "%~1"=="parar-tudo"   call "%T%\parar.bat" tudo & goto :eof
if /i "%~1"=="reiniciar"    call "%T%\parar.bat" & call "%T%\iniciar.bat" & goto :eof
if /i "%~1"=="backup"       powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\backup.ps1" %2 & goto :eof
if /i "%~1"=="restaurar"    call "%T%\restaurar.bat" & goto :eof
if /i "%~1"=="mercadolivre" powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\conectar-mercadolivre.ps1" & goto :eof
if /i "%~1"=="autostart"    goto autostart
if /i "%~1"=="compilar"     call "%~dp0achadinho\compilar.bat" & goto :eof
if /i "%~1"=="configurar"   powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\configurar.ps1" & goto :eof
if /i "%~1"=="instalar"     powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\configurar.ps1" -Completo & pause & goto :eof
if /i "%~x1"==".zip"        call "%T%\restaurar.bat" "%~1" & goto :eof

REM Computador novo (pedido do usuario em 2026-12-09: "migrar para outra maquina e so rodar o bat"):
REM se falta alguma peca, instala e configura tudo sozinho antes de mostrar o menu.
call :faltaAlgo
if defined FALTA goto instalar
goto menu

:instalar
cls
echo.
echo   ==========================================
echo      Robo das Ofertas - instalacao
echo   ==========================================
echo.
echo   Falta neste computador:%FALTA%
echo.
echo   Vou instalar e configurar tudo sozinho: Java, PostgreSQL, banco de dados,
echo   o programa, o inicio automatico com o Windows, e no fim abro o painel.
echo   Se houver um backup (ofertasdahora-*.zip) na pasta backups, pergunto se restauro.
echo   Precisa de internet. Leva uns 5 a 10 minutos. Nao feche esta janela.
echo.
pause
powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\configurar.ps1" -Completo
echo.
pause
goto menu

:faltaAlgo
set "FALTA="
if not exist "%~dp0achadinho\ferramentas\jdk25\bin\java.exe" set "FALTA=%FALTA% Java"
if not exist "%~dp0achadinho\ferramentas\maven\bin\mvn.cmd" set "FALTA=%FALTA% Maven"
set "PG="
if exist "%~dp0..\pgsql\bin\pg_ctl.exe" set "PG=1"
if exist "%~dp0pgsql\bin\pg_ctl.exe" set "PG=1"
if not defined PG set "FALTA=%FALTA% PostgreSQL"
if not exist "%~dp0apps\api\.env" set "FALTA=%FALTA% configuracao(.env)"
if not exist "%~dp0achadinho\alvo\achadinho.jar" set "FALTA=%FALTA% programa"
if not exist "%~dp0achadinho\OfertasDaHora.exe" set "FALTA=%FALTA% atalho(OfertasDaHora.exe)"
goto :eof

:menu
cls
echo.
echo   ==========================================
echo      Robo das Ofertas
echo   ==========================================
echo.
echo     1  Iniciar (PostgreSQL + sistema)
echo     2  Parar o sistema
echo     3  Fazer backup agora
echo     4  Restaurar um backup
echo     5  Conectar Mercado Livre (tunel para o OAuth)
echo     6  Ligar / desligar inicio automatico com o Windows
echo     7  Reiniciar (para e sobe de novo)
echo     8  Parar tudo (sistema e PostgreSQL)
echo     9  Recompilar o programa (depois de atualizar o codigo)
echo    10  Instalar / conferir este computador (faz tudo: Java, PostgreSQL, banco, programa)
echo.
echo     0  Sair
echo.
set "OP="
set /p "OP=  Escolha uma opcao: "
if "%OP%"=="1" call "%T%\iniciar.bat" & pause & goto menu
if "%OP%"=="2" call "%T%\parar.bat" & pause & goto menu
if "%OP%"=="3" powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\backup.ps1" & pause & goto menu
if "%OP%"=="4" call "%T%\restaurar.bat" & goto menu
if "%OP%"=="5" powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\conectar-mercadolivre.ps1" & goto menu
if "%OP%"=="6" call :autostart & goto menu
if "%OP%"=="7" call "%T%\parar.bat" & call "%T%\iniciar.bat" & pause & goto menu
if "%OP%"=="8" call "%T%\parar.bat" tudo & pause & goto menu
if "%OP%"=="9" call "%~dp0achadinho\compilar.bat" & pause & goto menu
if "%OP%"=="10" powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\configurar.ps1" -Completo & pause & goto menu
if "%OP%"=="0" goto :eof
goto menu

:autostart
REM Atalho na pasta Inicializar do Windows para o achadinho\OfertasDaHora.exe (sem janela, so o icone).
set "LNK=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\OfertasDaHora.lnk"
if exist "%LNK%" (
  del "%LNK%"
  echo   Inicio automatico REMOVIDO. O Robo das Ofertas nao sobe mais sozinho ao ligar o PC.
) else (
  if not exist "%~dp0achadinho\OfertasDaHora.exe" call "%~dp0achadinho\compilar.bat"
  powershell -NoProfile -ExecutionPolicy Bypass -Command "$s=(New-Object -ComObject WScript.Shell).CreateShortcut('%LNK%'); $s.TargetPath='%~dp0achadinho\OfertasDaHora.exe'; $s.WorkingDirectory='%~dp0achadinho'; $s.Description='Robo das Ofertas em segundo plano'; $s.Save()"
  echo   Inicio automatico INSTALADO. Ao ligar o PC, o PostgreSQL e o sistema sobem em segundo plano.
  echo   Use a mesma opcao de novo para remover.
)
timeout /t 6 >nul
goto :eof
