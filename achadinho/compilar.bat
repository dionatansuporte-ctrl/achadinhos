@echo off
REM Robo das Ofertas (Java) - gera alvo\achadinho.jar com o Java 25 e o Maven desta pasta (ferramentas\).
REM Nao precisa de Node nem de nada instalado no Windows.
setlocal
cd /d "%~dp0"
set "JAVA_HOME=%~dp0ferramentas\jdk25"
set "PATH=%JAVA_HOME%\bin;%PATH%"
if not exist "%JAVA_HOME%\bin\java.exe" (echo   ERRO: falta ferramentas\jdk25. & exit /b 2)
call "%~dp0ferramentas\maven\bin\mvn.cmd" -q -B package -DskipTests
if errorlevel 1 (echo   ERRO ao compilar. & exit /b 1)
echo   Pronto: alvo\achadinho.jar
REM OfertasDaHora.exe (abre tudo sem janela preta), com o compilador C# que ja vem no Windows.
set "CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if exist "%CSC%" (
  "%CSC%" /nologo /target:winexe /optimize+ /win32icon:lancador\OfertasDaHora.ico /out:OfertasDaHora.exe lancador\OfertasDaHora.cs >nul
  if errorlevel 1 (echo   AVISO: nao consegui gerar o OfertasDaHora.exe; use o OfertasDaHora.bat.) else (echo   Pronto: OfertasDaHora.exe)
)
REM O painel (tela) tambem, com o esbuild (sem Node). Em outro computador sem o fonte do painel
REM (apps\web\node_modules) ou sem o esbuild, mantem o painel ja pronto em achadinho\painel.
if exist "%~dp0..\apps\web\node_modules\react" if exist "%~dp0ferramentas\esbuild\esbuild.exe" (
  call "%~dp0compilar-painel.bat" || exit /b 1
  exit /b 0
)
if exist "%~dp0painel\index.html" (echo   Painel: mantido o que ja estava pronto em achadinho\painel.) else (echo   AVISO: painel nao encontrado em achadinho\painel.)
