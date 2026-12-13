# CRM WhatsApp - servidor en tu PC con Windows
# Instala lo necesario, arranca el servidor y lo publica en internet con Cloudflare (gratis).

$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$Host.UI.RawUI.WindowTitle = 'CRM WhatsApp - Servidor (no cierres esta ventana)'
$PORT = 3010

function Titulo($t) { Write-Host ''; Write-Host "=== $t ===" -ForegroundColor Green }
function Pausa { Write-Host ''; Read-Host 'Presiona Enter para salir' | Out-Null }

Titulo 'CRM WhatsApp - Servidor'

# ---------- 1. Node.js ----------
function NodeVersion {
    try { return [version]((& node -v).TrimStart('v')) } catch { return $null }
}
$v = NodeVersion
if (-not $v -or $v -lt [version]'22.13.0') {
    Titulo 'Instalando Node.js (solo la primera vez)'
    try {
        winget install -e --id OpenJS.NodeJS.LTS --accept-source-agreements --accept-package-agreements
    } catch {
        Write-Host 'No se pudo instalar automaticamente.' -ForegroundColor Yellow
    }
    $env:Path = [Environment]::GetEnvironmentVariable('Path', 'Machine') + ';' + [Environment]::GetEnvironmentVariable('Path', 'User')
    $v = NodeVersion
    if (-not $v -or $v -lt [version]'22.13.0') {
        Write-Host 'Instala Node.js (version LTS) desde https://nodejs.org y vuelve a abrir INICIAR-CRM.bat' -ForegroundColor Red
        Start-Process 'https://nodejs.org'
        Pausa; exit 1
    }
}
Write-Host "Node.js $v listo."

# ---------- 2. Dependencias ----------
if (-not (Test-Path 'node_modules')) {
    Titulo 'Instalando componentes (solo la primera vez)'
    & npm install --omit=dev --no-audit --no-fund
    if ($LASTEXITCODE -ne 0) { Write-Host 'Fallo npm install. Revisa tu internet.' -ForegroundColor Red; Pausa; exit 1 }
}

# ---------- 3. Datos de Meta ----------
if (-not (Test-Path 'config.env')) {
    Titulo 'Datos de tu WhatsApp (solo la primera vez)'
    Write-Host 'Los sacas de developers.facebook.com -> tu app -> WhatsApp -> Configuracion de la API.'
    Write-Host 'Si todavia no los tienes, deja en blanco y el CRM funciona sin mensajes; luego edita config.env con el Bloc de notas.'
    Write-Host ''
    $token = Read-Host 'Pega tu TOKEN de acceso (WA_TOKEN)'
    $phone = Read-Host 'Pega el Identificador del numero de telefono (WA_PHONE_NUMBER_ID)'
    $waba = Read-Host 'Pega el Identificador de la cuenta de WhatsApp Business (WA_WABA_ID, Enter para omitir)'
    $verify = 'crm' + (-join ((48..57) + (97..122) | Get-Random -Count 14 | ForEach-Object { [char]$_ }))
    $lines = @(
        "WA_TOKEN=$($token.Trim())",
        "WA_PHONE_NUMBER_ID=$($phone.Trim())",
        "WA_WABA_ID=$($waba.Trim())",
        "WA_VERIFY_TOKEN=$verify",
        'WA_APP_SECRET=',
        'DEFAULT_CC=52',
        'DATA_DIR=datos',
        "PORT=$PORT"
    )
    [IO.File]::WriteAllLines((Join-Path $PSScriptRoot 'config.env'), $lines)
    Write-Host 'Guardado en config.env' -ForegroundColor Green

    $r = Read-Host 'Quieres que esta PC NO se suspenda cuando este conectada a la corriente? (s/n)'
    if ($r -match '^[sS]') {
        powercfg /change standby-timeout-ac 0
        Write-Host 'Listo: la PC no se suspendera con el cargador conectado.'
    }
    $r = Read-Host 'Quieres que el servidor arranque solo al prender la PC? (s/n)'
    if ($r -match '^[sS]') {
        $startup = [Environment]::GetFolderPath('Startup')
        $ws = New-Object -ComObject WScript.Shell
        $lnk = $ws.CreateShortcut((Join-Path $startup 'CRM WhatsApp Servidor.lnk'))
        $lnk.TargetPath = Join-Path $PSScriptRoot 'INICIAR-CRM.bat'
        $lnk.WorkingDirectory = $PSScriptRoot
        $lnk.WindowStyle = 7
        $lnk.Save()
        Write-Host 'Listo: arrancara al iniciar Windows.'
    }
}
# ---------- Respaldos automaticos en OneDrive ----------
$cfgText = Get-Content 'config.env' -Raw
if ($cfgText -notmatch '(?m)^BACKUP_DIR=') {
    $od = @($env:OneDrive, $env:OneDriveConsumer, $env:OneDriveCommercial) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
    if ($od) {
        $bk = Join-Path $od 'CRM-WhatsApp-Respaldos'
        Add-Content 'config.env' "BACKUP_DIR=$bk"
        Add-Content 'config.env' 'BACKUP_HOURS=1'
        Add-Content 'config.env' 'BACKUP_KEEP=72'
        Write-Host "Respaldos automaticos activados en OneDrive: $bk" -ForegroundColor Green
    } else {
        Add-Content 'config.env' 'BACKUP_DIR='
        Write-Host 'No encontre OneDrive en esta PC: los respaldos automaticos quedan apagados.' -ForegroundColor Yellow
        Write-Host 'Para activarlos, inicia sesion en OneDrive, borra la linea BACKUP_DIR= de config.env y reinicia.' -ForegroundColor Yellow
    }
}
$cfg = @{}
Get-Content 'config.env' | ForEach-Object { if ($_ -match '^\s*([A-Z_]+)\s*=\s*(.*)$') { $cfg[$matches[1]] = $matches[2] } }
if ($cfg['PORT']) { $PORT = [int]$cfg['PORT'] }

# ---------- 4. Cloudflare (tunel gratis para tener direccion publica) ----------
if (-not (Test-Path 'cloudflared.exe')) {
    Titulo 'Descargando Cloudflare Tunnel (solo la primera vez)'
    $arch = if ([Environment]::Is64BitOperatingSystem) { 'amd64' } else { '386' }
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-$arch.exe" -OutFile 'cloudflared.exe' -UseBasicParsing
}

# ---------- 5. Cerrar copias anteriores que hayan quedado abiertas ----------
$here = $PSScriptRoot
Get-CimInstance Win32_Process -Filter "Name='node.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*server.js*' -and $_.CommandLine -like '*config.env*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-CimInstance Win32_Process -Filter "Name='cloudflared.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.ExecutablePath -like "$here*" } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 1

# ---------- 6. Arrancar servidor ----------
Titulo 'Arrancando servidor'
function StartServer {
    return Start-Process -FilePath 'node' -ArgumentList '--no-warnings', '--env-file=config.env', 'server.js' `
        -WorkingDirectory $here -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $here 'servidor.log') -RedirectStandardError (Join-Path $here 'servidor-errores.log')
}
$server = StartServer
$ok = $false
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Milliseconds 700
    try { Invoke-WebRequest "http://localhost:$PORT/" -UseBasicParsing -TimeoutSec 2 | Out-Null; $ok = $true; break } catch { }
}
if (-not $ok) {
    Write-Host 'El servidor no arranco. Errores:' -ForegroundColor Red
    Get-Content 'servidor-errores.log' -ErrorAction SilentlyContinue | Select-Object -Last 20
    Pausa; exit 1
}
Write-Host "Servidor funcionando en http://localhost:$PORT"

# ---------- 7. Tunel ----------
Titulo 'Publicando en internet'
Remove-Item 'tunel.log' -ErrorAction SilentlyContinue
$tunnel = Start-Process -FilePath (Join-Path $here 'cloudflared.exe') `
    -ArgumentList 'tunnel', '--no-autoupdate', '--url', "http://localhost:$PORT", '--logfile', (Join-Path $here 'tunel.log') `
    -WorkingDirectory $here -WindowStyle Hidden -PassThru
$url = $null
for ($i = 0; $i -lt 60 -and -not $url; $i++) {
    Start-Sleep -Seconds 1
    if (Test-Path 'tunel.log') {
        $m = Select-String -Path 'tunel.log' -Pattern 'https://[a-z0-9-]+\.trycloudflare\.com' -AllMatches | Select-Object -First 1
        if ($m) { $url = $m.Matches[0].Value }
    }
}
if (-not $url) {
    Write-Host 'No se pudo crear la direccion publica. Revisa tu internet y vuelve a abrir INICIAR-CRM.bat' -ForegroundColor Red
    Stop-Process -Id $server.Id -Force -ErrorAction SilentlyContinue
    Pausa; exit 1
}

$webhook = "$url/webhook"
@(
    "Direccion para la app:      $url",
    "Webhook para Meta:          $webhook",
    "Token de verificacion:      $($cfg['WA_VERIFY_TOKEN'])",
    "Fecha:                      $(Get-Date)"
) | Set-Content 'DIRECCION.txt'
try { Set-Clipboard -Value $url } catch { }

Clear-Host
Write-Host ''
Write-Host '  CRM WhatsApp - SERVIDOR ENCENDIDO' -ForegroundColor Green
Write-Host '  ---------------------------------'
Write-Host ''
Write-Host '  1) En la app, escribe esta direccion de servidor (ya esta copiada):'
Write-Host "     $url" -ForegroundColor Cyan
Write-Host ''
Write-Host '  2) En Meta -> WhatsApp -> Configuracion -> Webhook -> Editar:'
Write-Host "     URL de devolucion de llamada:  $webhook" -ForegroundColor Cyan
Write-Host "     Token de verificacion:         $($cfg['WA_VERIFY_TOKEN'])" -ForegroundColor Cyan
Write-Host '     y suscribete al campo "messages".'
Write-Host ''
Write-Host '  IMPORTANTE: esta direccion cambia cada vez que reinicias el servidor.' -ForegroundColor Yellow
Write-Host '  Si cambia, actualizala en Meta y en la app. Queda guardada en DIRECCION.txt' -ForegroundColor Yellow
if ($cfg['BACKUP_DIR']) { Write-Host "  Respaldo cada hora en: $($cfg['BACKUP_DIR'])" -ForegroundColor Green }
if (-not $cfg['WA_TOKEN']) { Write-Host '  Aun no pusiste los datos de WhatsApp: edita config.env y reinicia.' -ForegroundColor Yellow }
Write-Host ''
Write-Host '  Deja esta ventana abierta (puedes minimizarla). Para apagar: cierrala.'
Write-Host ''

# ---------- 8. Vigilar: si algo se cae, se vuelve a levantar ----------
try {
    while ($true) {
        Start-Sleep -Seconds 5
        if ($server.HasExited) {
            Write-Host "$(Get-Date -Format HH:mm) El servidor se detuvo; reiniciando..." -ForegroundColor Yellow
            $server = StartServer
        }
        if ($tunnel.HasExited) {
            Write-Host "$(Get-Date -Format HH:mm) Se cayo el tunel. Cierra y vuelve a abrir INICIAR-CRM.bat (la direccion cambiara)." -ForegroundColor Red
            break
        }
    }
} finally {
    Stop-Process -Id $server.Id -Force -ErrorAction SilentlyContinue
    Stop-Process -Id $tunnel.Id -Force -ErrorAction SilentlyContinue
}
Pausa
