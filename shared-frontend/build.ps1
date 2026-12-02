param(
    [Parameter(Mandatory=$true)][string]$JavaHome,
    [Parameter(Mandatory=$true)][string]$AndroidSdk,
    [string]$MeetingSdkRoot,
    [string]$SourceRoot,
    [string]$ArkuiXSdk,
    [string]$OpenHarmonySdk,
    [string]$BuildTools,
    [string]$BuildNode,
    [switch]$Offline,
    [ValidateSet('debug', 'release')][string]$BuildMode = 'debug'
)
# Keep named arguments, positional arguments and switches on the historical entry point.
& (Join-Path $PSScriptRoot '../scripts/build-shared.ps1') @PSBoundParameters
