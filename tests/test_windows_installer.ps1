[CmdletBinding()]
param([string]$JavaHome, [string]$Preview)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
. (Join-Path $root 'pzo_windows_setup.ps1')

# The fixture uses a temporary game directory even when the real game is running.
function Test-GameRunning { $false }

if (!$JavaHome) {
    $installed = @(Find-Games | Select-Object -First 1)
    if (!$installed) { throw 'Pass -JavaHome or use a machine with Project Zomboid installed.' }
    $JavaHome = Split-Path (Split-Path $installed[0].Java)
}
$temp = Join-Path ([IO.Path]::GetTempPath()) ('PZO setup test ' + [guid]::NewGuid().ToString('N'))
$null = [IO.Directory]::CreateDirectory($temp)

function Assert($Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

try {
    $gameFolder = Join-Path $temp 'game'
    $user = Join-Path $temp 'user'
    $null = [IO.Directory]::CreateDirectory($gameFolder)
    $null = [IO.Directory]::CreateDirectory((Join-Path $user 'Lua'))
    foreach ($file in 'projectzomboid.jar', 'ProjectZomboid64.exe') {
        [IO.File]::WriteAllBytes((Join-Path $gameFolder $file), [byte[]]@())
    }
    $null = New-Item -ItemType Junction -Path (Join-Path $gameFolder 'jre64') -Target $JavaHome
    $settings = Join-Path $user $script:SettingsName
    [IO.File]::WriteAllText($settings, '{"beta_opt_in":true,"compat_mode":"off"}', $script:Utf8)
    $stock = '{"mainClass":"zombie/gameStates/MainScreenState","classpath":["projectzomboid.jar"],"vmArgs":["-XX:+UseG1GC"]}'
    [IO.File]::WriteAllText((Join-Path $gameFolder $script:ConfigName), $stock, $script:Utf8)
    $target = Get-Game $gameFolder $user
    $stockBatch = [Text.Encoding]::GetEncoding(28591).GetBytes("@echo off`r`n@rem customized: $([char]233)`n@exit /b 7")
    [IO.File]::WriteAllBytes($target.Batch, $stockBatch)
    Assert (!(Get-GameState $target).Installed) 'Stock batch was detected as a PZO installation.'
    $profile = Get-JvmSettings $target
    $plan = New-SetupPlan $target install both $profile serial 3 $false $root
    Assert ([IO.File]::ReadAllText($target.Config) -ceq $stock) 'Review changed the active launcher.'
    $backup = Invoke-SetupPlan $plan
    Assert ([IO.File]::Exists((Join-Path $backup 'files.json'))) 'Backup manifest missing.'
    Assert (Test-PzoBatch (Read-Bytes $target.Batch)) 'Stock batch was not patched.'
    Assert (Test-EqualBytes (Get-StockBatch (Read-Bytes $target.Batch)) $stockBatch) 'Original batch contents changed.'
    $prefs = Read-Json (Read-Bytes $settings) $settings
    Assert ($prefs['preserve_gc'] -eq $true -and $prefs['beta_opt_in'] -eq $true) 'Preference merge failed.'
    $configured = Read-Json (Read-Bytes $target.Config) $target.Config
    Assert ((Get-Selectors $configured) -ceq '-XX:+UseSerialGC') 'Wrong collector.'
    Assert ($configured['vmArgs'] -ccontains '-Xmx3g') 'Wrong heap.'
    $javaResult = Invoke-Java $target @('-version', ('@' + $target.BatchArgs))
    Assert $javaResult.Success "Java rejected the alternative argument file. $($javaResult.Output)"
    $installedArgs = Read-Bytes $target.BatchArgs
    [IO.File]::WriteAllText($target.BatchArgs, '"-Dtest=spaces here"', $script:Utf8)
    Push-Location $gameFolder
    try {
        # .\ because cmd skips the current folder for bare names when NoDefaultCurrentDirectoryInExePath is set
        $output = cmd.exe /d /c '.\ProjectZomboid64.bat -version 2>&1'
        Assert ($LASTEXITCODE -eq 0 -and ($output -join ' ') -match 'version "') 'Patched batch failed to run Java or forward arguments.'
    } finally {
        Pop-Location
        [IO.File]::WriteAllBytes($target.BatchArgs, $installedArgs)
    }

    $configured['vmArgs'] += '-XX:+UseParallelGC'
    $configured['windows'] = @{ '10.0' = @{ vmArgs = @('-XX:+UseZGC -XX:+UseEpsilonGC', '-Dkeep=Spaces here') } }
    $configured['osx'] = @{ odd = @(@{ vmArgs = @('-XX:-UseG1GC', '-DkeepQuoted="a -XX:+UseZGC"') }) }
    [IO.File]::WriteAllBytes($target.Config, (Encode-Json $configured))
    $plan = New-SetupPlan $target repair both $profile serial 3 $false $root
    $null = Invoke-SetupPlan $plan
    $configured = Read-Json (Read-Bytes $target.Config) $target.Config
    Assert (@(Get-Selectors $configured).Count -eq 1) 'A nested collector survived repair.'
    Assert ($configured['windows']['10.0']['vmArgs'] -contains '-Dkeep=Spaces here') 'Platform JVM option lost.'
    Assert ($configured['osx']['odd'][0]['vmArgs'] -contains '-DkeepQuoted="a -XX:+UseZGC"') 'Quoted JVM value lost.'
    $profile = Get-JvmSettings $target
    Assert ($profile.Selected -eq 'serial' -and $profile.SelectedHeap -eq 3072) 'Setup forgot the selected settings.'
    $plan = New-SetupPlan $target repair both $profile $null $null $false $root
    Assert ($plan.Files.Count -eq 0) 'Repeated repair changed the installation.'

    if ($Preview) {
        Initialize-Wizard $gameFolder $user
        $script:ViewTest = @{ State = 0; Failure = $null; Complete = $false; Preview = [IO.Path]::GetFullPath($Preview) }
        $testHeartbeat = [Windows.Threading.DispatcherTimer]::new()
        $testHeartbeat.Interval = [TimeSpan]::FromMilliseconds(125)
        $testHeartbeat.Add_Tick({
            if ($script:Job) { return }
            try {
                if ($script:ViewTest.State -eq 0) {
                    Assert ($script:Pane -eq 'DetectPane' -and $script:Window.Icon.PixelWidth -eq 48 -and $script:Ui.BrandIcon.Source.PixelWidth -eq 96) 'Detection or icon failed.'
                    $script:SelectedAction = 'repair'
                    Show-Detect
                    Assert ($script:Ui.Next.Content -eq 'Review changes') 'The main path should go directly to review.'
                    $script:Ui.Secondary.RaiseEvent([Windows.RoutedEventArgs]::new([Windows.Controls.Primitives.ButtonBase]::ClickEvent))
                } elseif ($script:ViewTest.State -eq 1) {
                    Assert ($script:Pane -eq 'ConfigurePane') "Configure failed: $($script:Ui.MessageText.Text)"
                    $script:Ui.Secondary.RaiseEvent([Windows.RoutedEventArgs]::new([Windows.Controls.Primitives.ButtonBase]::ClickEvent))
                    Assert ($script:Ui.CollectorPicker.SelectedIndex -ge 0) 'Recommended collector reset failed.'
                    $script:Ui.CollectorPicker.SelectedIndex = [Array]::IndexOf(@($script:DetectedJvm.Supported), 'serial')
                    $script:Ui.HeapInput.Text = '3'
                    $script:Window.UpdateLayout()
                    $view = $script:Window.Content
                    $bitmap = [Windows.Media.Imaging.RenderTargetBitmap]::new(
                        [int]$view.ActualWidth, [int]$view.ActualHeight, 96, 96, [Windows.Media.PixelFormats]::Pbgra32)
                    $bitmap.Render($view)
                    $encoder = [Windows.Media.Imaging.PngBitmapEncoder]::new()
                    $encoder.Frames.Add([Windows.Media.Imaging.BitmapFrame]::Create($bitmap))
                    $stream = [IO.File]::Create($script:ViewTest.Preview)
                    try { $encoder.Save($stream) } finally { $stream.Dispose() }
                    $script:Ui.Next.RaiseEvent([Windows.RoutedEventArgs]::new([Windows.Controls.Primitives.ButtonBase]::ClickEvent))
                } else {
                    Assert ($script:Pane -eq 'ReviewPane') "Review failed: $($script:Ui.MessageText.Text)"
                    Assert ($script:Plan.GC -eq 'Serial GC' -and $script:Plan.Heap -eq '3 GiB') 'Window review lost the selected settings.'
                    $script:ViewTest.Complete = $true
                    $script:Window.Close()
                }
                $script:ViewTest.State++
            } catch {
                $script:ViewTest.Failure = $_
                $script:Window.Close()
            }
        })
        $deadline = [Windows.Threading.DispatcherTimer]::new()
        $deadline.Interval = [TimeSpan]::FromSeconds(35)
        $deadline.Add_Tick({ $script:Window.Close() })
        $testHeartbeat.Start()
        $deadline.Start()
        try { $null = $script:Window.ShowDialog() }
        finally { $testHeartbeat.Stop(); $deadline.Stop() }
        if ($script:ViewTest.Failure) { throw $script:ViewTest.Failure }
        Assert $script:ViewTest.Complete "Wizard smoke test timed out at step $($script:ViewTest.State), pane $script:Pane, job $($script:Job.Task)."
    }

    $plan = New-SetupPlan $target repair standard $profile serial 3 $false $root
    $null = Invoke-SetupPlan $plan
    Assert (Test-EqualBytes (Read-Bytes $target.Batch) $stockBatch) 'Steam-only mode did not restore the batch.'
    Assert (![IO.File]::Exists($target.BatchArgs)) 'Steam-only mode left PZO batch arguments behind.'

    $legacyArgs = [IO.Path]::ChangeExtension($target.LegacyBatch, '.args')
    [IO.File]::WriteAllText($target.LegacyBatch, '@echo off', $script:Utf8)
    [IO.File]::WriteAllBytes($legacyArgs, $installedArgs)
    [IO.File]::WriteAllText($target.Config, $stock, $script:Utf8)
    Assert ((Get-GameState $target).Mode -eq 'alternative') 'Legacy alternative mode was not detected.'
    $profile = Get-JvmSettings $target
    Assert ($profile.Selected -eq 'serial' -and $profile.SelectedHeap -eq 3072) 'Legacy JVM settings were lost.'
    $plan = New-SetupPlan $target update alternative $profile $null $null $false $root
    $null = Invoke-SetupPlan $plan
    Assert (Test-PzoBatch (Read-Bytes $target.Batch)) 'Updating legacy alternative mode did not patch the stock batch.'
    Assert (![IO.File]::Exists($target.LegacyBatch) -and ![IO.File]::Exists($legacyArgs)) 'Legacy launcher files survived update.'
    Assert ([IO.File]::ReadAllText($target.Config) -ceq $stock) 'Alternative-only mode changed the Steam launcher.'
    $plan = New-SetupPlan $target uninstall standard $null $null $null $false $root
    $null = Invoke-SetupPlan $plan
    Assert ([IO.File]::ReadAllText($target.Config) -ceq $stock) 'Stock launcher restoration failed.'
    Assert (![IO.File]::Exists($target.Engine)) 'Uninstall left the engine behind.'
    Assert (Test-EqualBytes (Read-Bytes $target.Batch) $stockBatch) 'Uninstall did not restore the batch.'
    Assert (![IO.File]::Exists($target.BatchArgs)) 'Uninstall left PZO batch arguments behind.'
    & {
        $steam = Join-Path $temp 'steam'
        $steamConfig = Join-Path $steam 'userdata\123\config\localconfig.vdf'
        $null = [IO.Directory]::CreateDirectory((Split-Path $steamConfig))
        function Get-SteamRoots { $steam }
        foreach ($file in 'ZombieBuddy.jar', 'zbNative.dll') {
            [IO.File]::WriteAllBytes((Join-Path $gameFolder $file), [byte[]]@())
        }
        $vdf = @'
    "108600"
    {
        "cloud"
        {
        }
        "LaunchOptions" "-debug"
    }
    "123456"
    {
        "LaunchOptions" "-agentlib:zbNative --"
    }
'@
        [IO.File]::WriteAllText($steamConfig, $vdf)
        $plan = New-SetupPlan $target install both $profile serial 3 $false $root
        $configured = Read-Json $plan.Files[$target.Config] $target.Config
        Assert ($configured['classpath'] -ccontains 'ZombieBuddy.jar') 'Steam launcher lost the ZombieBuddy JAR.'
        Assert ($configured['vmArgs'] -ccontains '-agentlib:zbNative') 'Another app disabled the Steam ZombieBuddy agent.'
        Assert ($script:Utf8.GetString($plan.Files[$target.BatchArgs]).Contains('"-agentlib:zbNative"')) 'Batch lost the ZombieBuddy agent.'
        [IO.File]::WriteAllText($steamConfig, $vdf.Replace('-debug', '-agentlib:zbNative=policy=prompt -- -debug'))
        $plan = New-SetupPlan $target install both $profile serial 3 $false $root
        $configured = Read-Json $plan.Files[$target.Config] $target.Config
        Assert ($configured['classpath'] -ccontains 'ZombieBuddy.jar') 'Steam launch options disabled the ZombieBuddy JAR.'
        Assert ($configured['vmArgs'] -cnotcontains '-agentlib:zbNative') 'Steam launcher duplicated the external agent.'
        Assert ($script:Utf8.GetString($plan.Files[$target.BatchArgs]).Contains('"-agentlib:zbNative"')) 'Batch relied on Steam for ZombieBuddy.'
    }
    'Windows installer checks passed.'
} finally {
    # Delete the junction itself before removing the temp fixture.
    $junction = Join-Path $temp 'game\jre64'
    if ([IO.Directory]::Exists($junction)) { [IO.Directory]::Delete($junction) }
    $verified = [IO.Path]::GetFullPath($temp)
    if ($verified.StartsWith([IO.Path]::GetTempPath(), [StringComparison]::OrdinalIgnoreCase) -and
        [IO.Path]::GetFileName($verified).StartsWith('PZO setup test ')) {
        [IO.Directory]::Delete($verified, $true)
    }
}
