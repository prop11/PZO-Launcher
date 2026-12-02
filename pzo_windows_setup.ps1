[CmdletBinding()]
param(
    [string]$Game,
    [string]$UserData,
    [ValidateSet('install','update','repair','uninstall')][string]$Action,
    [ValidateSet('standard','both','alternative')][string]$Mode,
    [ValidateSet('g1','shenandoah','zgc','parallel','serial')][string]$Collector,
    [string]$MaxHeap,
    [switch]$List,
    [switch]$Latest,
    [switch]$DryRun,
    [switch]$Yes
)

$ErrorActionPreference = 'Stop'
$script:SetupRoot = $PSScriptRoot
$script:CoreScript = Join-Path $script:SetupRoot 'pzo_windows_core.ps1'
. $script:CoreScript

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
    $plan = New-SetupPlan $target $Action $launchMode $null $Collector $MaxHeap $Latest.IsPresent $script:SetupRoot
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
    foreach ($name in 'DetectPane','ConfigurePane','ReviewPane','ProgressPane','MessagePane') {
        $script:Ui[$name].Visibility = if ($name -eq $Pane) { 'Visible' } else { 'Collapsed' }
    }
    for ($i = 0; $i -lt $script:Steps.Count; $i++) {
        $item = $script:Steps[$i]
        $item.Circle.Fill = if ($i -eq $Stage) { $script:Brushes.Accent } else { $script:Brushes.Sidebar }
        $item.Circle.Stroke = if ($i -eq $Stage) { $script:Brushes.Accent } else { $script:Brushes.Edge }
        $item.Number.Foreground = if ($i -eq $Stage) { $script:Brushes.Ink } else { $script:Brushes.Muted }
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
    Set-Screen 0 'Choose your game' 'Select an installation and what you want PZO Setup to do.' 'DetectPane'
    $script:Ui.DetectError.Text = $script:Notice
    $script:Ui.GamePicker.Visibility = if ($script:Target) { 'Visible' } else { 'Collapsed' }
    $script:Ui.DetectOptions.Visibility = if ($script:Target) { 'Visible' } else { 'Collapsed' }
    if (!$script:Target) {
        $script:Ui.Detected.Text = 'Choose the game folder to continue.'
        Set-Footer 'Close' $null
        return
    }
    $state = Get-GameState $script:Target
    $script:Ui.Detected.Text = if ($state.Version) { "PZO $($state.Version) installed" }
        elseif ($state.Installed) { 'Existing PZO configuration detected' } else { 'PZO is ready to install' }
    $actions = if ($state.Installed) { @('update','repair','uninstall') } else { @('install') }
    if ($script:SelectedAction -notin $actions) { $script:SelectedAction = $actions[0] }
    $script:Ui.Actions.Children.Clear()
    foreach ($value in $actions) {
        $button = [Windows.Controls.Button]::new()
        $button.Tag = $value
        $button.Content = Get-ActionTitle $value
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
    }[$script:SelectedAction]
    $script:Ui.Latest.Visibility = if ($script:SelectedAction -eq 'update') { 'Visible' } else { 'Collapsed' }
    $script:Ui.ModePane.Visibility = if ($script:SelectedAction -eq 'uninstall') { 'Collapsed' } else { 'Visible' }
    $script:Ui.LaunchMode.SelectedIndex = [Array]::IndexOf(@($script:Modes.Keys), $script:SelectedMode)
    $next = if ($script:SelectedAction -eq 'uninstall') { 'Review changes' } else { 'Configure JVM' }
    Set-Footer 'Exit' $next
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
    $script:Notice = ''
    Show-Detect
}

function Show-Configure {
    Set-Screen 1 'Configure JVM' 'Choose the garbage collector and maximum heap for this installation.' 'ConfigurePane'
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

function Open-Configure {
    if ($script:DetectedJvm) { Show-Configure; return }
    Show-Progress 1 'Configure JVM' "Checking the game's Java runtime and system memory." 'Probing available collectors'
    Start-SetupJob 'profile' @($script:Target)
}

function Save-Configure {
    $index = $script:Ui.CollectorPicker.SelectedIndex
    if ($index -ge 0) { $script:ChosenCollector = $script:DetectedJvm.Supported[$index] }
    $script:ChosenHeap = $script:Ui.HeapInput.Text.Trim()
}

function Open-Review {
    Show-Progress 2 'Review changes' 'Checking the engine package and validating the proposed settings.' 'Reading launcher settings'
    $latest = $script:SelectedAction -eq 'update' -and $script:Ui.Latest.IsChecked
    Start-SetupJob 'plan' @($script:Target, $script:SelectedAction, $script:SelectedMode, $script:DetectedJvm,
                            $script:ChosenCollector, $script:ChosenHeap, [bool]$latest, $script:SetupRoot)
}

function Show-Review($Plan) {
    $script:Plan = $Plan
    $title = Get-ActionTitle $Plan.Action
    Set-Screen 2 "$title PZO" "Windows  |  $($Plan.Game.Root)" 'ReviewPane'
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
    $next = if ($Plan.Files.Count) { "Apply $($Plan.Action)" } else { 'Done' }
    Set-Footer 'Back' $next
}

function Show-Complete($Backup) {
    $title = Get-ActionTitle $script:Plan.Action
    $instruction = if ($script:Plan.Mode -eq 'alternative') { "Start the game with $script:BatchName in the game folder." }
        elseif ($script:Plan.Mode -eq 'both') { "Start the game from Steam or run $script:BatchName in the game folder." }
        else { 'Start Project Zomboid from Steam or the game launcher.' }
    Set-Screen 3 "$title complete" $instruction 'MessagePane'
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

function Start-SetupJob([string]$Task, [object[]]$Parameters) {
    $worker = [PowerShell]::Create()
    $null = $worker.AddScript({
        param($coreScript, $taskName, $values)
        $ErrorActionPreference = 'Stop'
        . $coreScript
        switch ($taskName) {
            'discover' { Find-Games $values[0] }
            'profile' { Get-JvmSettings $values[0] }
            'plan' { New-SetupPlan @values }
            'apply' { Invoke-SetupPlan $values[0] }
        }
    }).AddArgument($script:CoreScript).AddArgument($Task).AddArgument($Parameters)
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
        }
    } catch {
        $errorText = if ($job.Worker.Streams.Error.Count) { $job.Worker.Streams.Error[0].Exception.Message }
            else { $_.Exception.Message }
        Show-Failure $errorText
    } finally { $job.Worker.Dispose() }
}

function New-WizardArtwork {
    $script:Brushes = @{}
    foreach ($name in 'Accent','Ink','Edge','Text','Muted') { $script:Brushes[$name] = $script:Window.FindResource($name) }
    $script:Brushes.Sidebar = [Windows.Media.SolidColorBrush]::new([Windows.Media.ColorConverter]::ConvertFromString('#151d18'))
    $icon = Join-Path $script:SetupRoot 'app.ico'
    if ([IO.File]::Exists($icon)) {
        $stream = [IO.File]::OpenRead($icon)
        try {
            $decoder = [Windows.Media.Imaging.IconBitmapDecoder]::new(
                $stream, [Windows.Media.Imaging.BitmapCreateOptions]::PreservePixelFormat,
                [Windows.Media.Imaging.BitmapCacheOption]::OnLoad)
            $frame = $decoder.Frames | Sort-Object { [math]::Abs($_.PixelWidth - 48) } | Select-Object -First 1
            $script:Ui.BrandIcon.Source = $frame
            $script:Window.Icon = $frame
        } finally { $stream.Dispose() }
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
        $null = $mark.Children.Add($circle)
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
        [pscustomobject]@{ Circle = $circle; Number = $number; Title = $heading }
    })
    for ($row = 0; $row -lt 9; $row++) {
        $line = [Windows.Shapes.Polyline]::new()
        $color = if ($row -eq 3) { '#465c36' } else { '#273b2c' }
        $line.Stroke = [Windows.Media.SolidColorBrush]::new([Windows.Media.ColorConverter]::ConvertFromString($color))
        for ($x = 0; $x -le 240; $x += 5) {
            $y = 16 + 13 * $row + 11 * [math]::Sin($x / 41 + $row / 6) - 0.11 * $x
            $line.Points.Add([Windows.Point]::new($x, $y))
        }
        $null = $script:Ui.Contours.Children.Add($line)
    }
}

function Initialize-Wizard([string]$InitialGame, [string]$InitialUserData) {
    Add-Type -AssemblyName PresentationFramework, PresentationCore, WindowsBase, System.Windows.Forms
    $layout = Join-Path $script:SetupRoot 'pzo_windows_setup.xaml'
    $xml = [Xml.XmlReader]::Create($layout)
    try { $script:Window = [Windows.Markup.XamlReader]::Load($xml) }
    finally { $xml.Dispose() }
    $script:Ui = @{}
    foreach ($name in @('Contours','BrandIcon','StepRows','TitleText','Description','DetectPane','ConfigurePane','ReviewPane',
        'ProgressPane','MessagePane','Back','Next','Secondary','Activity','Browse','GamePicker','Detected','DetectError',
        'DetectOptions','Actions','ActionDescription','Latest','ModePane','LaunchMode','CollectorPicker','HeapInput',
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
    $script:Ui.Secondary.Add_Click({
        $jvm = $script:DetectedJvm
        $script:Ui.CollectorPicker.SelectedIndex = [Array]::IndexOf(@($jvm.Supported), $jvm.Recommended)
        $script:Ui.HeapInput.Text = ($jvm.Heap / 1024).ToString('0.##########', $script:Invariant)
        $script:Ui.HeapError.Text = ''
    })
    $script:Ui.Back.Add_Click({
        if ($script:Stage -eq 0) { $script:Window.Close() }
        elseif ($script:Stage -eq 1 -or $script:SelectedAction -eq 'uninstall' -or !$script:DetectedJvm) {
            if ($script:Pane -eq 'ConfigurePane') { Save-Configure }
            Show-Detect
        } else { Show-Configure }
    })
    $script:Ui.Next.Add_Click({
        try {
            if ($script:Pane -eq 'MessagePane' -or $script:Ui.Next.Content -eq 'Done') {
                $script:Window.Close()
            } elseif ($script:Stage -eq 0) {
                if ($script:SelectedAction -eq 'uninstall') { Open-Review } else { Open-Configure }
            } elseif ($script:Stage -eq 1) {
                Save-Configure
                try { $null = Convert-Heap $script:ChosenHeap $script:DetectedJvm.Memory }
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
        if ($script:Job -and $script:Job.Task -eq 'apply') { $eventArgs.Cancel = $true }
    })
    $script:Window.Add_Closed({ $script:Timer.Stop() })
    Show-Progress 0 'Choose your game' 'Looking for Project Zomboid in your Steam libraries.' 'Searching Steam libraries'
    Start-SetupJob 'discover' @($InitialUserData)
}

if ($MyInvocation.InvocationName -ne '.') {
    try {
        if ($Action -or $List -or $DryRun -or $Yes -or $Mode -or $Collector -or $MaxHeap -or $Latest) {
            Invoke-SetupCli
        } else {
            Initialize-Wizard $Game $UserData
            $null = $script:Window.ShowDialog()
        }
    } catch {
        if ($Action -or $List -or $DryRun -or $Yes -or $Mode -or $Collector -or $MaxHeap -or $Latest) {
            Write-Error -ErrorAction Continue $_.Exception.Message
        } else {
            Add-Type -AssemblyName PresentationFramework
            $null = [Windows.MessageBox]::Show($_.Exception.Message, 'PZO Setup', 'OK', 'Error')
        }
        exit 1
    }
}
