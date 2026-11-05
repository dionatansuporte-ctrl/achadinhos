@echo off
REM Robo das Ofertas - gera o painel (React) em achadinho\painel SEM Node, com o esbuild.exe (programa proprio).
REM Fonte: apps\web\src (e as bibliotecas em apps\web\node_modules). O Java serve o painel em http://127.0.0.1:3333.
REM VITE_API_URL = "/": o painel chama a API no mesmo endereco em que foi aberto (localhost ou 127.0.0.1, sem CORS).
setlocal
for %%I in ("%~dp0..") do set "ROOT=%%~fI"
set "ESB=%~dp0ferramentas\esbuild\esbuild.exe"
set "WEB=%ROOT%\apps\web"
set "OUT=%~dp0painel"
if not exist "%ESB%" (echo   ERRO: falta ferramentas\esbuild\esbuild.exe. & exit /b 2)
if not exist "%WEB%\node_modules\react" (echo   ERRO: faltam as bibliotecas do painel em apps\web\node_modules. & exit /b 2)
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%\assets"
cd /d "%WEB%"
"%ESB%" src\main.tsx --bundle --minify --sourcemap=external --target=es2020 --jsx=automatic --loader:.svg=dataurl --loader:.png=dataurl ^
  --define:import.meta.env.VITE_API_URL="\"/\"" --define:process.env.NODE_ENV="\"production\"" ^
  --outfile="%OUT%\assets\app.js" --log-level=warning
if errorlevel 1 (echo   ERRO ao gerar o painel. & exit /b 1)
REM index.html: o mesmo do Vite, apontando para o app.js/app.css gerados.
powershell -NoProfile -ExecutionPolicy Bypass -Command "$h = [IO.File]::ReadAllText('%WEB%\index.html', [Text.Encoding]::UTF8); $h = $h -replace '<script type=\"module\" src=\"/src/main.tsx\"></script>', '<link rel=\"stylesheet\" href=\"/assets/app.css\" /><script src=\"/assets/app.js\" defer></script>'; [IO.File]::WriteAllText('%OUT%\index.html', $h, (New-Object Text.UTF8Encoding $false))"
echo   Pronto: painel gerado em achadinho\painel
