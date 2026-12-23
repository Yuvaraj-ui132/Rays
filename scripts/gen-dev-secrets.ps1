$ErrorActionPreference = 'Stop'

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RootDir = Split-Path -Parent $ScriptDir
$EnvFile = Join-Path $RootDir '.env'

function New-RandomHex([int]$ByteCount) {
    $bytes = New-Object byte[] $ByteCount
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    return ([System.BitConverter]::ToString($bytes) -replace '-', '').ToLowerInvariant()
}

$jwtSecret = New-RandomHex 32
$auditSecret = New-RandomHex 32
while ($auditSecret -eq $jwtSecret) {
    $auditSecret = New-RandomHex 32
}
$dbPassword = New-RandomHex 24
$paymentsDbPassword = New-RandomHex 24
$paymentsAdminToken = New-RandomHex 32
$paymentsProcessorSecret = New-RandomHex 32
while ($paymentsProcessorSecret -eq $jwtSecret -or $paymentsProcessorSecret -eq $auditSecret) {
    $paymentsProcessorSecret = New-RandomHex 32
}
$simulatorSharedSecret = New-RandomHex 32
while ($simulatorSharedSecret -eq $jwtSecret -or $simulatorSharedSecret -eq $auditSecret -or $simulatorSharedSecret -eq $paymentsProcessorSecret) {
    $simulatorSharedSecret = New-RandomHex 32
}
$checkoutInternalSecret = New-RandomHex 32
while ($checkoutInternalSecret -eq $jwtSecret -or $checkoutInternalSecret -eq $auditSecret -or $checkoutInternalSecret -eq $paymentsProcessorSecret -or $checkoutInternalSecret -eq $simulatorSharedSecret) {
    $checkoutInternalSecret = New-RandomHex 32
}
# Still required by HookmendClient startup validation even with OUTBOX_RELAY_ENABLED=false
$hookmendAdminToken = New-RandomHex 32
$rayspayIngestSecret = New-RandomHex 32

$content = @"
RAYSPAY_MODE=test
NODE_ENV=development

LEDGER_PORT=8081
LEDGER_BASE_URL=http://127.0.0.1:8081
POSTGRES_DB=rayspay_ledger_test
POSTGRES_USER=rayspay_ledger
POSTGRES_PASSWORD=$dbPassword

JWT_SECRET=$jwtSecret
AUDIT_HMAC_SECRET=$auditSecret
LEDGERGUARD_SECURITY_JWT_ISSUER=ledgerguard

PAYMENTS_PORT=8080
PAYMENTS_DB=rayspay_payments_test
PAYMENTS_DB_USER=rayspay_payments
PAYMENTS_DB_PASSWORD=$paymentsDbPassword
PAYMENTS_ADMIN_TOKEN=$paymentsAdminToken
PAYMENTS_PROCESSOR_SECRET=$paymentsProcessorSecret
LEDGER_JWT_ISSUER=ledgerguard

OUTBOX_RELAY_ENABLED=false
HOOKMEND_ADMIN_TOKEN=$hookmendAdminToken
RAYSPAY_INGEST_SECRET=$rayspayIngestSecret

SIMULATOR_SHARED_SECRET=$simulatorSharedSecret
SIMULATOR_SEED=rayspay-default-seed

CHECKOUT_PORT=3002
CHECKOUT_BASE_URL=http://127.0.0.1:3002
CHECKOUT_INTERNAL_SECRET=$checkoutInternalSecret
"@

# Write LF-normalized UTF-8 without BOM so Docker Compose parses cleanly
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($EnvFile, ($content -replace "`r`n", "`n"), $utf8NoBom)

Write-Host "Generated $EnvFile with fresh random development secrets."
