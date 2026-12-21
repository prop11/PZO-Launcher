[CmdletBinding()]
param(
    [string]$Game,
    [string]$UserData,
    [ValidateSet('install','update','repair','uninstall')][string]$Action,
    [ValidateSet('standard','both','alternative')][string]$Mode,
    [ValidateSet('g1','shenandoah','zgc','parallel','serial')][string]$Collector,
    [string]$MaxHeap,
    [string]$Release,
    [switch]$List,
    [switch]$Latest,
    [switch]$DryRun,
    [switch]$Yes
)

$ErrorActionPreference = 'Stop'
$script:Unattended = [bool]($Action -or $List -or $DryRun -or $Yes -or $Mode -or $Collector -or $MaxHeap -or $Latest -or $Release)
# The Workshop copy is started from Explorer (Steam takes no .bat), where the window closes with the script and takes
# the error with it. install.bat keeps its own window open, and unattended runs must never wait for a key.
# Constrained Language Mode has to be able to run this.
function Wait-BeforeClose {
    if ($script:Unattended -or $env:PZO_SETUP_BAT) { return }
    try { $null = Read-Host 'Press Enter to close this window' } catch {}
}
# Smart App Control or a company App Control policy runs untrusted scripts in Constrained Language Mode, where the
# window and file calls below all fail with errors that say nothing useful. Bypass doesn't lift it.
if ($ExecutionContext.SessionState.LanguageMode -ne 'FullLanguage') {
    Write-Host ''
    Write-Host 'Windows is running PZO Setup in restricted mode (Smart App Control or an App Control policy),'
    Write-Host 'so it cannot open its window or change game files.'
    Write-Host 'If you used PZO-Setup.zip: delete this folder, right-click the zip, choose Properties, tick Unblock,'
    Write-Host 'click OK, then Extract All again and run install.bat from the new folder.'
    Write-Host 'If you used the Workshop copy: get PZO-Setup.zip from github.com/prop11/PZO-Launcher/releases instead.'
    Wait-BeforeClose
    exit 1
}
$script:SetupRoot = $PSScriptRoot
$script:CoreScript = Join-Path $script:SetupRoot 'pzo_windows_core.ps1'
# Files from a downloaded zip carry the internet mark, and PowerShell asks before running them in a cmd window
# most people never look at. install.bat passes Bypass; this covers starting the .ps1 some other way.
foreach ($name in 'pzo_windows_setup.ps1', 'pzo_windows_core.ps1', 'pzo_windows_setup.xaml') {
    try { Unblock-File -LiteralPath (Join-Path $script:SetupRoot $name) -ErrorAction Stop } catch {}
}
try { . $script:CoreScript }
catch {
    if ($MyInvocation.InvocationName -eq '.') { throw }
    Write-Host ''
    Write-Host 'PZO Setup could not load pzo_windows_core.ps1:'
    Write-Host $_.Exception.Message -ForegroundColor Red
    Write-Host 'Windows or your antivirus may have blocked or removed it. Get PZO-Setup.zip from'
    Write-Host 'github.com/prop11/PZO-Launcher/releases, or post a picture of this window in the PZO Discord.'
    Wait-BeforeClose
    exit 1
}

function Invoke-SetupCli {
    $games = if ($Game) { Get-Game $Game $UserData } else { @(Find-Games $UserData) }
    $games = @($games | Where-Object { $_ })
    if ($List) {
        foreach ($item in $games) { "Windows  $($item.Root)" }
        return
    }
    if ($games.Count -ne 1) { throw 'Specify the game folder with -Game.' }
    if (!$Action) { throw 'Choose an action with -Action install, update, repair or uninstall.' }
    $target = $games[0]
    $launchMode = if ($Mode) { $Mode } else { (Get-GameState $target).Mode }
    if ($Release -and $Latest) { throw 'Choose either -Release or -Latest.' }
    $selectedRelease = if ($Release) {
        $match = Get-RecentEngineReleases | Where-Object { $_.Tag -ceq $Release } | Select-Object -First 1
        if (!$match) { throw "PZO $Release is not among the five recent engine releases." }
        $match
    }
    $plan = New-SetupPlan $target $Action $launchMode $null $Collector $MaxHeap $Latest.IsPresent $script:SetupRoot $selectedRelease
    "$($plan.Action) PZO  |  $($plan.Version)  |  Windows"
    $target.Root
    "Launch: $($script:Modes[$plan.Mode])  |  Collector: $($plan.GC)  |  Heap: $($plan.Heap)"
    $plan.Notes
    foreach ($path in $plan.Files.Keys) {
        $verb = if ($null -eq $plan.Files[$path]) { 'Remove' } else { 'Write ' }
        "  $verb  $path"
    }
    if ($DryRun -or !$plan.Files.Count) { return }
    if (!$Yes) {
        if ((Read-Host 'Apply these changes? [y/N]') -ne 'y') { return }
    }
    $backup = Invoke-SetupPlan $plan
    "$($plan.Action) complete. Backup: $backup"
}

function Set-Footer($Back, $Next, $Secondary = $null) {
    foreach ($name in 'Back', 'Next', 'Secondary') {
        $text = Get-Variable -Name $name -ValueOnly
        $script:Ui[$name].Content = $text
        $script:Ui[$name].Visibility = if ($text) { 'Visible' } else { 'Collapsed' }
    }
}

function Set-Screen([int]$Stage, [string]$Title, [string]$Description, [string]$Pane) {
    $script:Stage = $Stage
    $script:Pane = $Pane
    $script:Ui.TitleText.Text = $Title
    $script:Ui.Description.Text = $Description
    $script:Ui.FinishMascot.Visibility = 'Collapsed'
    foreach ($name in 'DetectPane','ConfigurePane','ReviewPane','ProgressPane','MessagePane') {
        $script:Ui[$name].Visibility = if ($name -eq $Pane) { 'Visible' } else { 'Collapsed' }
    }
    for ($i = 0; $i -lt $script:Steps.Count; $i++) {
        $item = $script:Steps[$i]
        $item.Circle.Fill = if ($i -eq $Stage) { $script:Brushes.Accent } else { $script:Brushes.Sidebar }
        $item.Circle.Stroke = if ($i -le $Stage) { $script:Brushes.Accent } else { $script:Brushes.Edge }
        $item.Number.Foreground = if ($i -eq $Stage) { $script:Brushes.Ink } else { $script:Brushes.Muted }
        $item.Number.Visibility = if ($i -lt $Stage) { 'Collapsed' } else { 'Visible' }
        $item.Check.Visibility = if ($i -lt $Stage) { 'Visible' } else { 'Collapsed' }
        $item.Title.Foreground = if ($i -le $Stage) { $script:Brushes.Text } else { $script:Brushes.Muted }
    }
}

function Show-Progress([int]$Stage, [string]$Title, [string]$Description, [string]$Activity) {
    Set-Screen $Stage $Title $Description 'ProgressPane'
    $script:Ui.Activity.Text = $Activity
    Set-Footer $null $null
}

function Get-ActionTitle([string]$Value) {
    return $Value.Substring(0,1).ToUpperInvariant() + $Value.Substring(1)
}

function Show-Detect {
    Set-Screen 0 'Choose your game' 'Confirm your game folder, then review the suggested setup.' 'DetectPane'
    $script:Ui.DetectError.Text = $script:Notice
    $script:Ui.VersionText.Text = 'BUILD 42'
    $script:Ui.GamePicker.Visibility = if ($script:Target) { 'Visible' } else { 'Collapsed' }
    $script:Ui.DetectOptions.Visibility = if ($script:Target) { 'Visible' } else { 'Collapsed' }
    if (!$script:Target) {
        $script:Ui.Detected.Text = 'Project Zomboid was not found. Choose Browse to find the game folder.'
        Set-Footer 'Close' $null
        return
    }
    $state = Get-GameState $script:Target
    $script:Ui.Detected.Text = if ($state.Version) { "PZO $($state.Version) installed" }
        elseif ($state.Installed) { 'Existing PZO configuration detected' } else { 'PZO is ready to install' }
    $actions = if ($state.Installed) { @('update','repair','uninstall') } else { @('install') }
    if ([IO.File]::Exists($script:Target.Engine)) { $actions += 'migrate' }
    if ($script:SelectedAction -notin $actions) { $script:SelectedAction = $actions[0] }
    $script:Ui.Actions.Children.Clear()
    foreach ($value in $actions) {
        $button = [Windows.Controls.Button]::new()
        $button.Tag = $value
        $button.Content = if ($value -eq 'migrate') { 'Config Migrator' } else { Get-ActionTitle $value }
        $button.Margin = [Windows.Thickness]::new(0,0,7,0)
        if ($value -eq $script:SelectedAction) { $button.Style = $script:Window.FindResource('Primary') }
        $button.Add_Click({
            param($sender, $eventArgs)
            $script:SelectedAction = [string]$sender.Tag
            $script:Notice = ''
            Show-Detect
        })
        $null = $script:Ui.Actions.Children.Add($button)
    }
    $script:Ui.ActionDescription.Text = @{
        install = 'Install the engine and configure the game launcher.'
        update = 'Replace the engine and refresh the launcher settings.'
        repair = 'Keep the installed engine and rebuild the launcher settings.'
        uninstall = 'Remove PZO and restore the game launch settings.'
        migrate = 'Refresh the Steam launcher configuration using your installed PZO engine.'
    }[$script:SelectedAction]
    if ($script:SelectedAction -eq 'migrate') {
        Set-Footer 'Exit' 'Run Config Migrator'
    } elseif ($script:SelectedAction -eq 'uninstall') {
        Set-Footer 'Exit' 'Review changes'
    } else {
        Set-Footer 'Exit' 'Review changes' 'Advanced options'
    }
}

function Set-GamePicker {
    $script:UpdatingPicker = $true
    try {
        $script:Ui.GamePicker.ItemsSource = @($script:Games | ForEach-Object { "Windows  |  $($_.Root)" })
        $script:Ui.GamePicker.SelectedIndex = [Array]::IndexOf(@($script:Games), $script:Target)
    } finally { $script:UpdatingPicker = $false }
}

function Select-Game($Target) {
    if ($script:Target -and $script:Target.Root -eq $Target.Root) { return }
    $script:Target = $Target
    $script:SelectedAction = ''
    $script:SelectedMode = (Get-GameState $Target).Mode
    $script:DetectedJvm = $null
    $script:ChosenCollector = $null
    $script:ChosenHeap = $null
    $script:SelectedRelease = $null
    $script:Notice = ''
    Show-Detect
}

function Show-Configure {
    $canChooseRelease = $script:SelectedAction -in 'install', 'update'
    $description = if ($canChooseRelease) { 'Change the PZO version, launch method or JVM settings.' }
        else { 'Change the launch method or JVM settings.' }
    Set-Screen 1 'Advanced options' $description 'ConfigurePane'
    $script:Ui.ReleasePane.Visibility = if ($canChooseRelease) { 'Visible' } else { 'Collapsed' }
    $script:Ui.LaunchMode.SelectedIndex = [Array]::IndexOf(@($script:Modes.Keys), $script:SelectedMode)
    Update-ReleasePicker
    $jvm = $script:DetectedJvm
    $script:Ui.CollectorPicker.ItemsSource = @($jvm.Supported | ForEach-Object { $script:Collectors[$_].Name })
    if (!$script:ChosenCollector) {
        $script:ChosenCollector = $jvm.Selected
        $script:ChosenHeap = ($jvm.SelectedHeap / 1024).ToString('0.##########', $script:Invariant)
    }
    $script:Ui.CollectorPicker.SelectedIndex = [Array]::IndexOf(@($jvm.Supported), $script:ChosenCollector)
    $script:Ui.HeapInput.Text = $script:ChosenHeap
    $script:Ui.HeapError.Text = ''
    $recommended = $script:Collectors[$jvm.Recommended].Name + ' / ' + ($jvm.Heap / 1024).ToString('0.###', $script:Invariant) + ' GiB'
    $memory = if ($jvm.Memory) { '  |  Detected RAM ' + $jvm.Memory.ToString('0.0', $script:Invariant) + ' GiB' } else { '' }
    $script:Ui.Recommended.Text = "Recommended  $recommended$memory"
    Set-Footer 'Back' 'Review changes' 'Use recommended'
}

function Update-ReleasePicker {
    $releases = @($script:Releases)
    $script:Ui.ReleasePicker.ItemsSource = @('Latest (recommended)') + @($releases | ForEach-Object { $_.Label })
    $script:Ui.ReleasePicker.SelectedIndex = 0
    if ($script:SelectedRelease) {
        $index = [Array]::IndexOf($releases, $script:SelectedRelease)
        if ($index -ge 0) { $script:Ui.ReleasePicker.SelectedIndex = $index + 1 }
    }
    $script:Ui.LoadReleases.Visibility = if ($releases.Count) { 'Collapsed' } else { 'Visible' }
}

function Open-Configure {
    if ($script:DetectedJvm) { Show-Configure; return }
    Show-Progress 1 'Configure JVM' "Checking the game's Java runtime and system memory." 'Probing available collectors'
    Start-SetupJob 'profile' @($script:Target)
}

function Save-Configure {
    $heap = $script:Ui.HeapInput.Text.Trim()
    $null = Convert-Heap $heap $script:DetectedJvm.Memory
    $index = $script:Ui.CollectorPicker.SelectedIndex
    if ($index -ge 0) { $script:ChosenCollector = $script:DetectedJvm.Supported[$index] }
    $script:ChosenHeap = $heap
    if ($script:SelectedAction -in 'install', 'update') {
        $releaseIndex = $script:Ui.ReleasePicker.SelectedIndex - 1
        $script:SelectedRelease = if ($releaseIndex -ge 0) { $script:Releases[$releaseIndex] }
    }
}

function Open-Review {
    Show-Progress 2 'Review changes' 'Checking the engine package and validating the proposed settings.' 'Reading launcher settings'
    $download = $script:SelectedAction -in 'install', 'update'
    $release = if ($download) { $script:SelectedRelease }
    Start-SetupJob 'plan' @($script:Target, $script:SelectedAction, $script:SelectedMode, $script:DetectedJvm,
                            $script:ChosenCollector, $script:ChosenHeap, $download, $script:SetupRoot, $release)
}

function Show-Review($Plan) {
    $script:Plan = $Plan
    $title = Get-ActionTitle $Plan.Action
    Set-Screen 2 "$title PZO" "Windows  |  $($Plan.Game.Root)" 'ReviewPane'
    if ($Plan.Version) { $script:Ui.VersionText.Text = "BUILD 42  /  $($Plan.Version)" }
    $script:Ui.ReviewVersion.Text = if ($Plan.Version) { $Plan.Version } else { 'Unknown version' }
    $script:Ui.ReviewGC.Text = $Plan.GC
    $script:Ui.ReviewHeap.Text = $Plan.Heap
    $script:Ui.ReviewMode.Text = if ($Plan.Action -ne 'uninstall') { $script:Modes[$Plan.Mode] } else { '' }
    $script:Ui.ReviewCount.Text = if ($Plan.Files.Count) { "Files to change: $($Plan.Files.Count)" } else { '' }
    $changes = @(foreach ($path in $Plan.Files.Keys) {
        $label = $path
        if ($path.StartsWith($Plan.Game.Root + '\', [StringComparison]::OrdinalIgnoreCase)) {
            $label = $path.Substring($Plan.Game.Root.Length + 1)
        }
        $verb = if ($null -eq $Plan.Files[$path]) { 'Remove' } else { 'Write' }
        "$verb  $label"
    })
    if (!$changes) { $changes = @('This installation is up to date.') }
    $script:Ui.ReviewDetails.Text = (@($Plan.Notes) + @('') + $changes) -join "`n"
    $next = if ($Plan.Files.Count) { "$title PZO" } else { 'Done' }
    Set-Footer 'Back' $next
}

function Show-Complete($Backup) {
    $title = Get-ActionTitle $script:Plan.Action
    $instruction = if ($script:Plan.Action -eq 'uninstall') { 'You can start Project Zomboid normally from Steam.' }
        elseif ($script:Plan.Mode -eq 'alternative') { "Start the game with $script:BatchName in the game folder." }
        elseif ($script:Plan.Mode -eq 'both') { "Start the game from Steam or run $script:BatchName in the game folder." }
        else { 'Start Project Zomboid from Steam or the game launcher.' }
    Set-Screen 3 "$title complete" $instruction 'MessagePane'
    $script:Ui.FinishMascot.Visibility = 'Visible'
    $script:Ui.MessageText.Text = "Backup folder`n$Backup"
    Set-Footer $null 'Done'
}

function Show-Failure([string]$ErrorText) {
    if ($script:Stage -eq 0) {
        $script:Notice = $ErrorText
        Show-Detect
        return
    }
    Set-Screen $script:Stage 'Setup could not continue' 'Read the error below, then go back to retry.' 'MessagePane'
    $script:Ui.MessageText.Text = $ErrorText
    Set-Footer 'Back' 'Close'
}

function New-SetupRunspace {
    # No console host: a trust prompt here waited in the cmd window behind the wizard. Without a host it fails
    # straight away and the error shows in a message box instead.
    $runspace = [RunspaceFactory]::CreateRunspace()
    $initializer = [PowerShell]::Create()
    try {
        $runspace.Open()
        $initializer.Runspace = $runspace
        $null = $initializer.AddScript({
            param($coreScript)
            $ErrorActionPreference = 'Stop'
            . $coreScript
        }).AddArgument($script:CoreScript).Invoke()
        if ($initializer.HadErrors) { throw $initializer.Streams.Error[0] }
        return $runspace
    } catch {
        $runspace.Dispose()
        throw
    } finally { $initializer.Dispose() }
}

function Start-SetupJob([string]$Task, [object[]]$Parameters) {
    $worker = [PowerShell]::Create()
    $worker.Runspace = $script:SetupRunspace
    $null = $worker.AddScript({
        param($taskName, $values)
        $ErrorActionPreference = 'Stop'
        switch ($taskName) {
            'discover' { Find-Games $values[0] }
            'profile' { Get-JvmSettings $values[0] }
            'plan' { New-SetupPlan @values }
            'apply' { Invoke-SetupPlan $values[0] }
            'releases' { Get-RecentEngineReleases }
            'migrate' { Invoke-ConfigMigration $values[0] }
        }
    }).AddArgument($Task).AddArgument($Parameters)
    try {
        $script:Job = [pscustomobject]@{ Task = $Task; Worker = $worker; Handle = $worker.BeginInvoke() }
        $script:Timer.Start()
    } catch {
        $worker.Dispose()
        Show-Failure $_.Exception.Message
    }
}

function Complete-SetupJob {
    if (!$script:Job -or !$script:Job.Handle.IsCompleted) { return }
    $script:Timer.Stop()
    $job = $script:Job
    $script:Job = $null
    try {
        $result = $job.Worker.EndInvoke($job.Handle)
        if ($job.Worker.HadErrors) { throw $job.Worker.Streams.Error[0] }
        switch ($job.Task) {
            'discover' {
                $script:Games = @($result | Where-Object { $_ })
                if ($script:Target) {
                    $script:Games = @($script:Target) + @($script:Games | Where-Object { $_.Root -ne $script:Target.Root })
                } elseif ($script:Games.Count) { $script:Target = $script:Games[0] }
                if ($script:Target) { $script:SelectedMode = (Get-GameState $script:Target).Mode }
                Set-GamePicker
                Show-Detect
            }
            'profile' { $script:DetectedJvm = $result[0]; Show-Configure }
            'plan' { Show-Review $result[0] }
            'apply' { Show-Complete $result[0] }
            'releases' {
                $script:Releases = @($result | ForEach-Object { $_ })
                $script:Ui.ReleaseStatus.Text = if ($script:Releases.Count) { '' } else { 'No earlier versions were found.' }
                Update-ReleasePicker
            }
            'migrate' {
                $message = if ($result[0]) { 'Launcher configuration updated.' } else { 'Launcher configuration is already up to date.' }
                Set-Screen 3 'Config Migrator complete' 'You can start Project Zomboid from Steam.' 'MessagePane'
                $script:Ui.MessageText.Text = $message
                Set-Footer $null 'Done'
            }
        }
    } catch {
        $failure = if ($job.Worker.Streams.Error.Count) { $job.Worker.Streams.Error[0].Exception }
            else { $_.Exception }
        if ($failure -is [System.Management.Automation.MethodInvocationException] -and $failure.InnerException) {
            $failure = $failure.InnerException
        }
        $errorText = $failure.Message
        if ($job.Task -eq 'releases') { $script:Ui.ReleaseStatus.Text = $errorText }
        else { Show-Failure $errorText }
    } finally {
        $job.Worker.Dispose()
        if ($job.Task -eq 'releases') {
            $script:Ui.Next.IsEnabled = $true
            $script:Ui.Back.IsEnabled = $true
            $script:Ui.LoadReleases.IsEnabled = $true
        }
    }
}

function New-WizardArtwork {
    $script:Brushes = @{}
    foreach ($name in 'Accent','Ink','Edge','Text','Muted') { $script:Brushes[$name] = $script:Window.FindResource($name) }
    $script:Brushes.Sidebar = $script:Window.FindResource('Sidebar')
    $icon = Join-Path $script:SetupRoot 'app.ico'
    if ([IO.File]::Exists($icon)) {
        $stream = [IO.File]::OpenRead($icon)
        try {
            $decoder = [Windows.Media.Imaging.IconBitmapDecoder]::new(
                $stream, [Windows.Media.Imaging.BitmapCreateOptions]::PreservePixelFormat,
                [Windows.Media.Imaging.BitmapCacheOption]::OnLoad)
            $frame = $decoder.Frames | Sort-Object { [math]::Abs($_.PixelWidth - 48) } | Select-Object -First 1
            $script:Window.Icon = $frame
            $script:Ui.BrandIcon.Source = $decoder.Frames | Sort-Object { [math]::Abs($_.PixelWidth - 96) } | Select-Object -First 1
        } finally { $stream.Dispose() }
    }
    $mascot = Join-Path $script:SetupRoot 'pzo_mascot.png'
    if ([IO.File]::Exists($mascot)) {
        $script:Ui.FinishMascot.Source = [Windows.Media.Imaging.BitmapImage]::new([Uri]::new($mascot))
    }
    $script:Steps = @(for ($i = 0; $i -lt 4; $i++) {
        $row = [Windows.Controls.StackPanel]::new()
        $row.Orientation = 'Horizontal'
        $row.Height = 65
        $row.VerticalAlignment = 'Top'
        $row.Margin = [Windows.Thickness]::new(0,3,0,0)
        $mark = [Windows.Controls.Grid]::new()
        $mark.Width = $mark.Height = 26
        $mark.VerticalAlignment = 'Top'
        $mark.Margin = [Windows.Thickness]::new(0,3,12,0)
        $circle = [Windows.Shapes.Ellipse]::new()
        $circle.StrokeThickness = 2
        $number = [Windows.Controls.TextBlock]::new()
        $number.Text = [string]($i + 1)
        $number.FontFamily = [Windows.Media.FontFamily]::new('Consolas')
        $number.FontSize = 13
        $number.FontWeight = 'Bold'
        $number.HorizontalAlignment = 'Center'
        $number.VerticalAlignment = 'Center'
        $check = [Windows.Shapes.Path]::new()
        $check.Data = [Windows.Media.Geometry]::Parse('M 7,13 L 11,17 L 20,8')
        $check.Stroke = $script:Brushes.Accent
        $check.StrokeThickness = 2
        $null = $mark.Children.Add($circle)
        $null = $mark.Children.Add($check)
        $null = $mark.Children.Add($number)
        $labels = [Windows.Controls.StackPanel]::new()
        $heading = [Windows.Controls.TextBlock]::new()
        $heading.Text = @('Detect','Configure','Review','Apply')[$i]
        $heading.FontSize = 16
        $heading.FontWeight = 'Bold'
        $sub = [Windows.Controls.TextBlock]::new()
        $sub.Text = @('Game installation','Collector and heap','Planned changes','Backup and install')[$i]
        $sub.FontSize = 12
        $sub.Foreground = $script:Brushes.Muted
        $null = $labels.Children.Add($heading)
        $null = $labels.Children.Add($sub)
        $null = $row.Children.Add($mark)
        $null = $row.Children.Add($labels)
        $null = $script:Ui.StepRows.Children.Add($row)
        [pscustomobject]@{ Circle = $circle; Number = $number; Check = $check; Title = $heading }
    })
    $pixelColors = @('#3c3a39', '#48403b', '#544741', '#625047')
    for ($row = 0; $row -lt 9; $row++) {
        for ($column = 0; $column -lt 27; $column++) {
            $noise = (($column * 73856093) -bxor ($row * 19349663)) % 1000
            if ($noise -gt (($row + 1) * 85)) { continue }
            $pixel = [Windows.Shapes.Rectangle]::new()
            $pixel.Width = $pixel.Height = 7
            $color = $pixelColors[[int][math]::Floor(($row + 1) * (1000 - $noise) / 2500)]
            $pixel.Fill = [Windows.Media.SolidColorBrush]::new([Windows.Media.ColorConverter]::ConvertFromString($color))
            [Windows.Controls.Canvas]::SetLeft($pixel, $column * 9 + 1)
            [Windows.Controls.Canvas]::SetTop($pixel, $row * 9 + 1)
            $null = $script:Ui.Pixels.Children.Add($pixel)
        }
    }
}

function Initialize-Wizard([string]$InitialGame, [string]$InitialUserData) {
    Add-Type -AssemblyName PresentationFramework, PresentationCore, WindowsBase, System.Windows.Forms
    $layout = Join-Path $script:SetupRoot 'pzo_windows_setup.xaml'
    $xml = [Xml.XmlReader]::Create($layout)
    try { $script:Window = [Windows.Markup.XamlReader]::Load($xml) }
    finally { $xml.Dispose() }
    $script:Ui = @{}
    foreach ($name in @('Pixels','BrandIcon','StepRows','VersionText','FinishMascot','TitleText','Description','DetectPane','ConfigurePane','ReviewPane',
        'ProgressPane','MessagePane','Back','Next','Secondary','Activity','Browse','GamePicker','Detected','DetectError',
        'DetectOptions','Actions','ActionDescription','ReleasePane','ReleasePicker','LoadReleases','ReleaseStatus','LaunchMode','CollectorPicker','HeapInput',
        'Recommended','HeapError','ReviewVersion','ReviewGC','ReviewHeap','ReviewMode','ReviewCount','ReviewDetails','MessageText')) {
        $script:Ui[$name] = $script:Window.FindName($name)
    }
    $script:WizardUserData = $InitialUserData
    $script:Games = @()
    $script:Target = if ($InitialGame) { Get-Game $InitialGame $InitialUserData } else { $null }
    $script:SelectedAction = ''
    $script:SelectedMode = 'standard'
    $script:Notice = ''
    $script:DetectedJvm = $null
    $script:ChosenCollector = $script:ChosenHeap = $null
    $script:Job = $null
    $script:Releases = @()
    $script:SelectedRelease = $null
    $script:Timer = [Windows.Threading.DispatcherTimer]::new()
    $script:Timer.Interval = [TimeSpan]::FromMilliseconds(75)
    $script:Timer.Add_Tick({ Complete-SetupJob })
    New-WizardArtwork
    $script:Ui.LaunchMode.ItemsSource = @($script:Modes.Values)
    $script:Ui.LaunchMode.Add_SelectionChanged({
        $index = $script:Ui.LaunchMode.SelectedIndex
        if ($index -ge 0) { $script:SelectedMode = @($script:Modes.Keys)[$index] }
    })
    $script:Ui.GamePicker.Add_SelectionChanged({
        $index = $script:Ui.GamePicker.SelectedIndex
        if (!$script:UpdatingPicker -and $index -ge 0) { Select-Game $script:Games[$index] }
    })
    $script:Ui.Browse.Add_Click({
        $picker = [Windows.Forms.FolderBrowserDialog]::new()
        try {
            $picker.Description = 'Choose the Project Zomboid installation folder.'
            $picker.ShowNewFolderButton = $false
            if ($script:Target) { $picker.SelectedPath = $script:Target.Root }
            if ($picker.ShowDialog() -eq 'OK') {
                try {
                    $chosen = Get-Game $picker.SelectedPath $script:WizardUserData
                    $existing = $script:Games | Where-Object { $_.Root -eq $chosen.Root } | Select-Object -First 1
                    if ($existing) { $chosen = $existing }
                    else { $script:Games += $chosen }
                    Select-Game $chosen
                    Set-GamePicker
                } catch { $script:Notice = $_.Exception.Message; Show-Detect }
            }
        } finally { $picker.Dispose() }
    })
    $script:Ui.LoadReleases.Add_Click({
        $script:Ui.LoadReleases.IsEnabled = $false
        $script:Ui.Back.IsEnabled = $false
        $script:Ui.Next.IsEnabled = $false
        $script:Ui.ReleaseStatus.Text = 'Loading earlier versions from GitHub...'
        Start-SetupJob 'releases' @()
    })
    $script:Ui.Secondary.Add_Click({
        if ($script:Pane -eq 'DetectPane') { Open-Configure; return }
        $jvm = $script:DetectedJvm
        $script:Ui.CollectorPicker.SelectedIndex = [Array]::IndexOf(@($jvm.Supported), $jvm.Recommended)
        $script:Ui.HeapInput.Text = ($jvm.Heap / 1024).ToString('0.##########', $script:Invariant)
        $script:Ui.HeapError.Text = ''
    })
    $script:Ui.Back.Add_Click({
        if ($script:Stage -eq 0) { $script:Window.Close() }
        elseif ($script:Stage -eq 1 -or $script:SelectedAction -eq 'uninstall' -or !$script:DetectedJvm) {
            Show-Detect
        } else { Show-Configure }
    })
    $script:Ui.Next.Add_Click({
        try {
            if ($script:Pane -eq 'MessagePane' -or $script:Ui.Next.Content -eq 'Done') {
                $script:Window.Close()
            } elseif ($script:Stage -eq 0) {
                if ($script:SelectedAction -eq 'migrate') {
                    Show-Progress 3 'Config Migrator' 'Keep this window open while setup updates the launcher.' 'Updating Steam launcher configuration'
                    Start-SetupJob 'migrate' @($script:Target)
                } else { Open-Review }
            } elseif ($script:Stage -eq 1) {
                try { Save-Configure }
                catch { $script:Ui.HeapError.Text = $_.Exception.Message; return }
                Open-Review
            } elseif ($script:Stage -eq 2) {
                $title = Get-ActionTitle $script:Plan.Action
                Show-Progress 3 "$title in progress" 'Keep this window open while setup applies the reviewed changes.' 'Backing up and applying files'
                Start-SetupJob 'apply' @($script:Plan)
            }
        } catch { Show-Failure $_.Exception.Message }
    })
    $script:Window.Add_Closing({
        param($sender, $eventArgs)
        if ($script:Job -and $script:Job.Task -in 'apply', 'migrate') { $eventArgs.Cancel = $true }
    })
    $script:SetupRunspace = New-SetupRunspace
    $script:Window.Add_Closed({
        $script:Timer.Stop()
        if ($script:Job) {
            $script:SetupRunspace.CloseAsync()
        } else {
            $script:SetupRunspace.Dispose()
        }
    })
    Show-Progress 0 'Choose your game' 'Looking for Project Zomboid in your Steam libraries.' 'Searching Steam libraries'
    Start-SetupJob 'discover' @($InitialUserData)
}

if ($MyInvocation.InvocationName -ne '.') {
    try {
        if ($script:Unattended) {
            Invoke-SetupCli
        } else {
            Initialize-Wizard $Game $UserData
            $null = $script:Window.ShowDialog()
        }
    } catch {
        $problem = $_.Exception.Message
        if ($script:Unattended) {
            Write-Error -ErrorAction Continue $problem
        } else {
            Write-Host $problem -ForegroundColor Red
            # The message box needs the same Windows parts as the setup window, so those can be what failed
            try {
                Add-Type -AssemblyName PresentationFramework
                $null = [Windows.MessageBox]::Show($problem, 'PZO Setup', 'OK', 'Error')
            } catch { Wait-BeforeClose }
        }
        exit 1
    }
}
