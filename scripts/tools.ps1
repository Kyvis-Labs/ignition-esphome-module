<#
.SYNOPSIS
    Run this repository's tooling (build, test, lint, module signing) in the shared Docker image.

.DESCRIPTION
    Nothing is installed on the host apart from Docker. The image is built from tools/Dockerfile.

    Commands:
      image            Build the tooling image (lokomoti/esphome-tools:local).
      add-ca <subject> Export a trusted root CA from the Windows store into tools/certs/ (for
                       TLS-inspecting proxies), then rebuild with 'image'.
      test   [args]    mvn test in the container.
      build  [args]    mvn package in the container (produces the unsigned .modl).
      shell            Interactive shell in the container with the repo at /work.
      lint             actionlint on .github/workflows.
      create-identity  Create the signing key in the private key folder (once, interactive).
      sign             Sign the unsigned .modl, then verify it (mounts the key folder read-only).
      verify [file]    Verify a signed .modl against signing/lokomoti-signing.sha256.
      tamper-test [file]  Check that tampered copies of a signed .modl are rejected.

    The private key folder defaults to %USERPROFILE%\.ignition-signing (override with
    $env:IGNITION_SIGNING_DIR). It is only mounted for create-identity and sign, which run with no
    network. It must not be inside the repository or a OneDrive folder.

.EXAMPLE
    .\scripts\tools.ps1 test
.EXAMPLE
    .\scripts\tools.ps1 build; .\scripts\tools.ps1 sign
#>
param(
    [Parameter(Position = 0)]
    [ValidateSet('image', 'add-ca', 'test', 'build', 'shell', 'lint', 'create-identity', 'sign', 'verify', 'tamper-test')]
    [string]$Command = 'test',

    [Parameter(Position = 1, ValueFromRemainingArguments = $true)]
    [string[]]$Rest = @()
)

$ErrorActionPreference = 'Stop'

$Repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$Image = 'lokomoti/esphome-tools:local'
$M2Volume = 'lokomoti-esphome-tools-m2'
$KeyDir = if ($env:IGNITION_SIGNING_DIR) { $env:IGNITION_SIGNING_DIR } else { Join-Path $env:USERPROFILE '.ignition-signing' }
$KeyDir = [System.IO.Path]::GetFullPath($KeyDir)

function Invoke-Docker {
    param([string[]]$DockerArgs)
    # Docker writes progress to stderr; in Windows PowerShell 5.1 that must not become a
    # terminating error when output is redirected. Failure is judged by the exit code only.
    $ErrorActionPreference = 'Continue'
    & docker @DockerArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

function Build-Image {
    Invoke-Docker @('build', '-t', $Image, (Join-Path $Repo 'tools'))
}

function Confirm-Image {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & docker image inspect $Image *> $null
    $found = ($LASTEXITCODE -eq 0)
    $ErrorActionPreference = $previous
    if (-not $found) {
        Write-Host "Tooling image $Image not found; building it first."
        Build-Image
    }
}

function Get-TtyArgs {
    if ([Console]::IsInputRedirected -or [Console]::IsOutputRedirected) { return @('-i') }
    return @('-i', '-t')
}

function Assert-SafeKeyDir {
    $oneDriveRoots = @($env:OneDrive, $env:OneDriveCommercial, $env:OneDriveConsumer) | Where-Object { $_ }
    if ($KeyDir -match 'OneDrive') {
        throw "Key folder '$KeyDir' looks like a OneDrive folder. Keep the signing key out of synced folders."
    }
    foreach ($root in $oneDriveRoots) {
        if ($KeyDir.StartsWith([System.IO.Path]::GetFullPath($root), [StringComparison]::OrdinalIgnoreCase)) {
            throw "Key folder '$KeyDir' is inside OneDrive ($root)."
        }
    }
    if ($KeyDir.StartsWith($Repo, [StringComparison]::OrdinalIgnoreCase)) {
        throw "Key folder '$KeyDir' is inside the repository."
    }
}

function Invoke-Tools {
    param(
        [string[]]$Cmd,
        [string[]]$ExtraArgs = @(),
        [switch]$NoNetwork,
        [switch]$Interactive
    )
    Confirm-Image
    $dockerArgs = @('run', '--rm')
    if ($Interactive) { $dockerArgs += Get-TtyArgs }
    if ($NoNetwork) { $dockerArgs += @('--network', 'none') }
    # Pass the password through by variable name only, so its value is never on a command line.
    if ($env:SIGNING_PASSWORD) { $dockerArgs += @('-e', 'SIGNING_PASSWORD') }
    $dockerArgs += @('-v', "${Repo}:/work", '-w', '/work') + $ExtraArgs + @($Image) + $Cmd
    Invoke-Docker $dockerArgs
}

switch ($Command) {
    'image' { Build-Image }
    'add-ca' {
        if ($Rest.Count -lt 1) { throw "Usage: tools.ps1 add-ca '<certificate subject text>'" }
        $pattern = [regex]::Escape($Rest[0])
        $certs = Get-ChildItem Cert:\LocalMachine\Root, Cert:\CurrentUser\Root |
            Where-Object { $_.Subject -match $pattern } |
            Sort-Object Thumbprint -Unique
        if (-not $certs) { throw "No trusted root certificate with a subject matching '$($Rest[0])'." }
        $certDir = Join-Path $Repo 'tools\certs'
        foreach ($cert in $certs) {
            $cn = if ($cert.Subject -match 'CN=([^,]+)') { $Matches[1] } else { $cert.Thumbprint }
            $name = ($cn -replace '[^A-Za-z0-9]+', '-').Trim('-').ToLowerInvariant()
            $pem = "-----BEGIN CERTIFICATE-----`n" +
                [Convert]::ToBase64String($cert.RawData, 'InsertLineBreaks').Replace("`r`n", "`n") +
                "`n-----END CERTIFICATE-----`n"
            $path = Join-Path $certDir "$name.crt"
            [System.IO.File]::WriteAllText($path, $pem)
            Write-Host "Exported $($cert.Subject) (thumbprint $($cert.Thumbprint)) to $path"
        }
        Write-Host "Rebuild the image to trust it: .\scripts\tools.ps1 image"
    }
    'test' {
        Invoke-Tools -Cmd (@('mvn', '-B', '-ntp', 'test') + $Rest) -ExtraArgs @('-v', "${M2Volume}:/root/.m2")
    }
    'build' {
        Invoke-Tools -Cmd (@('mvn', '-B', '-ntp', 'package') + $Rest) -ExtraArgs @('-v', "${M2Volume}:/root/.m2")
    }
    'shell' {
        Invoke-Tools -Cmd @('bash') -ExtraArgs @('-v', "${M2Volume}:/root/.m2") -Interactive
    }
    'lint' {
        # No double quotes inside: Windows PowerShell 5.1 mangles them when calling native commands.
        Invoke-Tools -Cmd @('bash', '-c', 'actionlint && shellcheck tools/bin/*.sh scripts/*.sh') -NoNetwork
        Write-Host 'lint: ok'
    }
    'create-identity' {
        Assert-SafeKeyDir
        if (-not (Test-Path $KeyDir)) { New-Item -ItemType Directory -Path $KeyDir | Out-Null }
        Write-Host "Creating the signing identity in $KeyDir"
        Invoke-Tools -Cmd @('create-signing-identity.sh') -ExtraArgs @('-v', "${KeyDir}:/keys") -NoNetwork -Interactive
    }
    'sign' {
        Assert-SafeKeyDir
        if (-not (Test-Path (Join-Path $KeyDir 'lokomoti-signing.p12'))) {
            throw "No keystore at $KeyDir\lokomoti-signing.p12. Run '.\scripts\tools.ps1 create-identity' first."
        }
        Invoke-Tools -Cmd @('sign-module.sh') -ExtraArgs @('-v', "${KeyDir}:/keys:ro") -NoNetwork -Interactive
    }
    'verify' {
        Invoke-Tools -Cmd (@('verify-module.sh') + $Rest) -NoNetwork
    }
    'tamper-test' {
        Invoke-Tools -Cmd (@('tamper-test.sh') + $Rest) -NoNetwork
    }
}
