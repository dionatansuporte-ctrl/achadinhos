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
if /i "%~x1"==".zip"        call "%T%\restaurar.bat" "%~1" & goto :eof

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
echo    10  Configurar este computador (primeira vez: Java, PostgreSQL, banco)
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
if "%OP%"=="10" powershell -NoProfile -ExecutionPolicy Bypass -File "%T%\configurar.ps1" & pause & goto menu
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
