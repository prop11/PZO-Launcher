$script:Engine = 'PZOptimEngine.jar'
$script:ConfigName = 'ProjectZomboid64.json'
$script:BatchName = 'ProjectZomboid64.bat'
$script:LegacyBatchName = 'ProjectZomboid64_PZO.bat'
$script:BatchArgsName = 'pzo-launcher.args'
$script:BatchStart = "@rem PZO launcher begin" + [Environment]::NewLine
$script:BatchEnd = "@rem PZO launcher end" + [Environment]::NewLine
$script:BatchEncoding = [Text.Encoding]::GetEncoding(28591)
$script:Entry = 'com/pzoptimizer/PZOEntrypoint'
$script:StockEntry = 'zombie/gameStates/MainScreenState'
$script:ReleaseUrl = 'https://github.com/prop11/PZO-Launcher/releases'
$script:ReleaseApi = 'https://api.github.com/repos/prop11/PZO-Launcher/releases'
$script:MaxEngineBytes = 100MB
$script:Utf8 = [Text.UTF8Encoding]::new($false)
$script:Selector = '^-XX:[+-]?Use(?:G1|Parallel(?:Old)?|Serial|ParNew|ConcMarkSweep|Z|Shenandoah|Epsilon|Graal)GC(?:=.*)?$'
$script:GcTuning = '^-XX:[+-]?(?:Z[A-Z]\w*|Shenandoah\w*|G1\w*|SoftMaxHeapSize|InitiatingHeapOccupancyPercent)(?:=.*)?$'
$script:Collectors = [ordered]@{
    g1 = @{ Name = 'G1'; Flags = @('-XX:+UseG1GC') }
    shenandoah = @{ Name = 'Generational Shenandoah'; Flags = @('-XX:+UseShenandoahGC', '-XX:ShenandoahGCMode=generational') }
    zgc = @{ Name = 'ZGC'; Flags = @('-XX:+UseZGC') }
    parallel = @{ Name = 'Parallel GC'; Flags = @('-XX:+UseParallelGC') }
    serial = @{ Name = 'Serial GC'; Flags = @('-XX:+UseSerialGC') }
}
$script:Modes = [ordered]@{
    standard = 'Normal Start'
    both = 'Normal Start and alternative batch'
    alternative = 'Alternative batch only'
}
$script:Tech = @('-XX:-CreateCoredumpOnCrash', '-XX:-OmitStackTraceInFastThrow', '-XX:+PerfDisableSharedMem',
    '-XX:+UnlockExperimentalVMOptions', '-XX:+UseSuperWord', '-XX:MaxInlineLevel=15', '-XX:InlineSmallCode=2500')
$script:SettingsName = 'Lua\pzo_config.json'
$script:Invariant = [Globalization.CultureInfo]::InvariantCulture
Add-Type -AssemblyName System.Web.Extensions
Add-Type -AssemblyName System.IO.Compression
$script:Json = [Web.Script.Serialization.JavaScriptSerializer]::new()
$script:Json.MaxJsonLength = [int]::MaxValue

function Read-Bytes([string]$Path) {
    if ([IO.File]::Exists($Path)) { return ,([IO.File]::ReadAllBytes($Path)) }
}

function Read-Json([byte[]]$Bytes, [string]$Path) {
    if ($null -eq $Bytes) { throw "Missing $Path." }
    $value = $script:Json.DeserializeObject($script:Utf8.GetString($Bytes).TrimStart([char]0xfeff))
    if ($value -isnot [Collections.IDictionary]) { throw "Expected a JSON object in $Path." }
    return $value
}

function Encode-Json($Document) {
    return ,($script:Utf8.GetBytes((ConvertTo-Json -InputObject $Document -Depth 100) + "`n"))
}

function Get-Game([string]$Path, [string]$UserData) {
    $root = [IO.Path]::GetFullPath($Path)
    if ((Split-Path $root -Leaf) -ieq 'projectzomboid' -and
        (Split-Path (Split-Path $root) -Leaf) -ieq 'projectzomboid') { $root = Split-Path $root }
    $exe = Join-Path $root 'ProjectZomboid64.exe'
    $jar = Join-Path $root 'projectzomboid.jar'
    $json = Join-Path $root $script:ConfigName
    if (!(Test-Path -LiteralPath $exe -PathType Leaf) -or !(Test-Path -LiteralPath $jar -PathType Leaf) -or
        !(Test-Path -LiteralPath $json -PathType Leaf)) {
        throw 'Choose the Project Zomboid folder containing its launcher, game JAR and launcher JSON.'
    }
    if (!$UserData) { $UserData = Join-Path ([Environment]::GetFolderPath('UserProfile')) 'Zomboid' }
    $backup = Join-Path $root 'Installer_Backups'
    [pscustomobject]@{
        Root = $root; Platform = 'Windows'; Config = $json; UserData = [IO.Path]::GetFullPath($UserData)
        Java = Join-Path $root 'jre64\bin\java.exe'; Engine = Join-Path $root $script:Engine
        Backup = $backup; Stock = Join-Path $backup "PZO_Stock\$script:ConfigName"
        Batch = Join-Path $root $script:BatchName
        BatchArgs = Join-Path $root $script:BatchArgsName
        LegacyBatch = Join-Path $root $script:LegacyBatchName
    }
}

function Get-SteamRoots {
    $roots = @(
        (Get-ItemPropertyValue 'HKCU:\Software\Valve\Steam' 'SteamPath' -ErrorAction SilentlyContinue)
        (Get-ItemPropertyValue 'HKLM:\Software\Valve\Steam' 'InstallPath' -ErrorAction SilentlyContinue)
        (Get-ItemPropertyValue 'HKLM:\Software\WOW6432Node\Valve\Steam' 'InstallPath' -ErrorAction SilentlyContinue)
    )
    foreach ($folder in @(${env:ProgramFiles(x86)}, $env:ProgramFiles)) {
        if ($folder) { $roots += Join-Path $folder 'Steam' }
    }
    $roots | Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Container) } | Select-Object -Unique
}

function Find-Games([string]$UserData) {
    $candidates = foreach ($steam in Get-SteamRoots) {
        Join-Path $steam 'steamapps\common\ProjectZomboid'
        $vdf = Join-Path $steam 'steamapps\libraryfolders.vdf'
        if ([IO.File]::Exists($vdf)) {
            foreach ($library in [regex]::Matches([IO.File]::ReadAllText($vdf), '"path"\s+"([^"]+)"')) {
                Join-Path ($library.Groups[1].Value.Replace('\\', '\')) 'steamapps\common\ProjectZomboid'
            }
        }
    }
    $candidates = @($candidates) + @(foreach ($drive in [IO.DriveInfo]::GetDrives()) {
        if ($drive.IsReady -and $drive.DriveType -in @('Fixed', 'Removable')) {
            Join-Path $drive.RootDirectory 'SteamLibrary\steamapps\common\ProjectZomboid'
            Join-Path $drive.RootDirectory 'GOG Games\Project Zomboid'
        }
    })
    $seen = @{}
    foreach ($candidate in $candidates) {
        try {
            $game = Get-Game $candidate $UserData
            if (!$seen.ContainsKey($game.Root)) { $game; $seen[$game.Root] = $true }
        } catch { continue }
    }
}

function Get-JarInfo([byte[]]$Bytes) {
    if ($null -eq $Bytes) { return }
    $stream = [IO.MemoryStream]::new($Bytes, $false)
    try {
        $archive = [IO.Compression.ZipArchive]::new($stream, [IO.Compression.ZipArchiveMode]::Read)
        try {
            $manifest = $archive.GetEntry('META-INF/MANIFEST.MF')
            if (!$manifest -or !$archive.GetEntry('com/pzoptimizer/PZOEntrypoint.class')) { return }
            $reader = [IO.StreamReader]::new($manifest.Open())
            try { $version = [regex]::Match($reader.ReadToEnd(), '(?m)^Implementation-Version:\s*([^\r\n]+)') }
            finally { $reader.Dispose() }
            $supports = $false
            $class = $archive.GetEntry('com/pzoptimizer/PZOConfig.class')
            if ($class) {
                $data = [IO.MemoryStream]::new()
                $inputStream = $class.Open()
                try {
                    $inputStream.CopyTo($data)
                    $supports = [Text.Encoding]::ASCII.GetString($data.ToArray()).Contains('preserve_gc')
                } finally { $inputStream.Dispose(); $data.Dispose() }
            }
            [pscustomobject]@{ Version = if ($version.Success) { $version.Groups[1].Value.Trim() } else { 'Unknown version' }; Preserve = $supports }
        } finally { $archive.Dispose() }
    } catch [IO.InvalidDataException] { return }
    finally { $stream.Dispose() }
}

function Test-Pzo([byte[]]$Bytes) {
    return ($null -ne $Bytes -and $script:Utf8.GetString($Bytes) -match 'PZOptimEngine\.jar|PZOEntrypoint|pzo_native64')
}

function Test-PzoBatch([byte[]]$Bytes) {
    return ($null -ne $Bytes -and $script:BatchEncoding.GetString($Bytes).StartsWith($script:BatchStart, [StringComparison]::Ordinal))
}

function Get-StockBatch([byte[]]$Bytes) {
    if ($null -eq $Bytes) { return }
    if (!(Test-PzoBatch $Bytes)) { return ,$Bytes }
    $text = $script:BatchEncoding.GetString($Bytes)
    $end = $text.IndexOf($script:BatchEnd, $script:BatchStart.Length, [StringComparison]::Ordinal)
    $offset = $end + $script:BatchEnd.Length
    if ($end -lt 0 -or $offset -ge $text.Length) {
        throw "The PZO block in $script:BatchName is incomplete. Verify game files in Steam, then retry."
    }
    return ,($script:BatchEncoding.GetBytes($text.Substring($offset)))
}

function Get-GameState($Game) {
    $info = Get-JarInfo (Read-Bytes $Game.Engine)
    $marked = Test-Pzo (Read-Bytes $Game.Config)
    $alt = (Test-PzoBatch (Read-Bytes $Game.Batch)) -or [IO.File]::Exists($Game.LegacyBatch)
    [pscustomobject]@{
        Version = if ($info) { $info.Version } else { $null }
        Installed = $marked -or $alt -or [IO.File]::Exists($Game.Engine)
        Mode = if ($alt -and $marked) { 'both' } elseif ($alt) { 'alternative' } else { 'standard' }
    }
}

function Quote-Argument([string]$Value) {
    return '"' + ($Value -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1') + '"'
}

function Invoke-Java($Game, [string[]]$Flags, [switch]$RunClass) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $Game.Java
    if (!$RunClass) { $Flags += '-version' }
    $info.Arguments = (@(foreach ($arg in $Flags) { Quote-Argument $arg }) -join ' ')
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.WorkingDirectory = $Game.Root
    foreach ($key in '_JAVA_OPTIONS', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS') { $info.EnvironmentVariables.Remove($key) }
    $process = [Diagnostics.Process]::Start($info)
    try {
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $timeout = if ($RunClass) { 30000 } else { 15000 }
        if (!$process.WaitForExit($timeout)) { $process.Kill(); throw 'The game Java command timed out.' }
        [pscustomobject]@{ Success = $process.ExitCode -eq 0; Output = ($stderr.Result + $stdout.Result).Trim() }
    } finally { $process.Dispose() }
}

function Expand-JvmArgs($Values) {
    if ($null -eq $Values) { return }
    if ($Values -isnot [Collections.IList]) { throw 'Expected a list of JVM arguments.' }
    foreach ($entry in $Values) {
        if ($entry -isnot [string]) { throw 'Expected a JVM argument string.' }
        $value = $entry.Trim()
        if (!$value) { continue }
        $start = 0
        foreach ($part in [regex]::Matches($value, '(?:[^\s"'']+|"[^"]*"|''[^'']*'')+')) {
            if ($part.Index -gt $start -and $part.Value.StartsWith('-')) {
                $value.Substring($start, $part.Index - $start).Trim()
                $start = $part.Index
            }
        }
        $value.Substring($start)
    }
}

function Get-HeapMiB([string]$Arg) {
    if ($Arg -cmatch '^-Xm[sx](\d+)([kKmMgG]?)$') {
        $size = [double]$Matches[1]
        switch ($Matches[2].ToLowerInvariant()) {
            'g' { return $size * 1024 }
            'm' { return $size }
            'k' { return $size / 1024 }
            default { return $size / 1MB }
        }
    }
    return 0
}

function Convert-Heap([string]$Value, [double]$Memory) {
    $amount = 0.0
    if (![double]::TryParse($Value, [Globalization.NumberStyles]::Float, $script:Invariant, [ref]$amount) -or
        [double]::IsNaN($amount) -or $amount -lt 0.5 -or $amount -ge [math]::Pow(2,43) -or
        ($Memory -gt 0 -and $amount -gt [math]::Round($Memory, 2))) {
        $limit = if ($Memory -gt 0) { " up to $($Memory.ToString('0.00', $script:Invariant)) GiB" } else { '' }
        throw "Enter a maximum heap of at least 0.5 GiB$limit."
    }
    return [long][math]::Round($amount * 1024, [MidpointRounding]::AwayFromZero)
}

function Get-Preference([byte[]]$Bytes, [string]$Path) {
    if ($null -eq $Bytes) { return @{} }
    try { return Read-Json $Bytes $Path }
    catch { throw "Invalid PZO engine settings in $Path. Repair that JSON before applying setup." }
}

function Get-JvmSettings($Game) {
    if (![IO.File]::Exists($Game.Java)) { throw 'The bundled Java runtime is missing. Verify the game files in Steam.' }
    $jvm = Invoke-Java $Game @('-XX:+PrintFlagsFinal')
    if (!$jvm.Success -or $jvm.Output -notmatch 'version "(?:1\.)?(\d+)') {
        throw 'The bundled Java runtime could not start. Verify game files and try again.'
    }
    $major = [int]$Matches[1]
    if ($major -lt 17) { throw 'PZO requires a Java 17 or newer game runtime.' }
    $memory = 0.0
    try { $memory = (Get-CimInstance Win32_ComputerSystem -ErrorAction Stop).TotalPhysicalMemory / 1GB } catch {}
    $prefs = Join-Path $Game.UserData $script:SettingsName
    $settings = Get-Preference (Read-Bytes $prefs) $prefs
    $compat = [Environment]::ProcessorCount -le 4 -or ($memory -gt 0 -and $memory -lt 7.5)
    if ($jvm.Output -match '(?m)^\s*intx\s+UseAVX\s*:?=\s*([01])\b') { $compat = $true }
    if ($settings['compat_mode'] -eq 'on') { $compat = $true }
    if ($settings['compat_mode'] -eq 'off') { $compat = $false }
    $supported = @(foreach ($key in $script:Collectors.Keys) {
        if ((Invoke-Java $Game $script:Collectors[$key].Flags).Success) { $key }
    })
    if (!$supported) { throw 'The bundled Java runtime rejected all available collectors.' }
    $recommended = $supported[0]
    if ($major -ge 25 -and $memory -ge 15 -and !$compat -and $supported -contains 'shenandoah') { $recommended = 'shenandoah' }
    $capacity = [math]::Round($memory)
    $heap = if ($capacity -gt 20) { 16384 } elseif ($capacity -gt 12) { 8192 } elseif ($capacity -gt 5 -or !$capacity) { 6144 } else { 4096 }
    if ($memory -gt 0 -and $memory -lt 6) { $heap = [math]::Min($heap, [math]::Max(512, [math]::Floor($memory * 512))) }
    $currentArgs = @()
    try {
        $config = Read-Json (Read-Bytes $Game.Config) $Game.Config
        $currentArgs = @(Expand-JvmArgs $config['vmArgs'])
        if ($settings['preserve_gc'] -eq $true -and (Get-GameState $Game).Mode -eq 'alternative') {
            $argumentFile = if (Test-PzoBatch (Read-Bytes $Game.Batch)) { $Game.BatchArgs }
                else { [IO.Path]::ChangeExtension($Game.LegacyBatch, '.args') }
            if ([IO.File]::Exists($argumentFile)) {
                $currentArgs = @([IO.File]::ReadAllLines($argumentFile) | ForEach-Object { $script:Json.DeserializeObject($_) })
            }
        }
    } catch {}
    $savedGc = $recommended
    $existing = @($currentArgs | Where-Object { $_ -match $script:Selector -and $_.StartsWith('-XX:+') })
    if ($settings['preserve_gc'] -eq $true -and $existing.Count -eq 1) {
        foreach ($key in $supported) {
            if ($script:Collectors[$key].Flags[0] -ceq $existing[0]) { $savedGc = $key; break }
        }
    }
    $savedHeap = $heap
    foreach ($arg in $currentArgs) {
        if ($arg.StartsWith('-Xmx') -and $arg -cne '-Xmx3072m') {
            $size = Get-HeapMiB $arg
            if ($size -ge 512 -and (!$memory -or $size / 1024 -le $memory)) { $savedHeap = $size }
        }
    }
    [pscustomobject]@{ JavaMajor = $major; Memory = $memory; Compat = $compat; Supported = $supported
        Recommended = $recommended; Heap = $heap; Selected = $savedGc; SelectedHeap = $savedHeap }
}

function Get-OptionKey([string]$Arg) {
    if ($Arg -cmatch '^-Xm[sx]') { return $Arg.Substring(0,4) }
    return (($Arg -split '=', 2)[0] -replace '^-XX:[+-]', '-XX:')
}

function Test-Managed([string]$Arg, $Keys) {
    return ($Arg -match $script:Selector -or $Arg -cmatch $script:GcTuning -or
        $Arg -ceq '-XX:MaxGCPauseMillis=16' -or
        ($Arg -match '^-agent' -and $Arg -match 'pzoptimengine\.jar|pzo_native64|zbNative') -or
        $Keys.Contains((Get-OptionKey $Arg)))
}

function Remove-ManagedArgs($Document, $Keys, [bool]$Root = $false) {
    if ($Document -is [Collections.IDictionary]) {
        foreach ($key in @($Document.Keys)) {
            if ($key -ceq 'vmArgs') {
                $kept = @(Expand-JvmArgs $Document[$key] | Where-Object { !(Test-Managed $_ $Keys) })
                if ($kept.Count -or $Root) { $Document[$key] = $kept }
                else { $null = $Document.Remove($key) }
            } else { Remove-ManagedArgs $Document[$key] $Keys }
        }
    } elseif ($Document -is [Collections.IList]) {
        foreach ($item in $Document) { Remove-ManagedArgs $item $Keys }
    }
}

function Remove-EmptyPlatformBlocks($Document) {
    foreach ($platform in 'windows', 'linux', 'osx', 'macos') {
        $block = $Document[$platform]
        if ($block -isnot [Collections.IDictionary]) { continue }
        foreach ($key in @($block.Keys)) {
            if ($block[$key] -is [Collections.IDictionary] -and $block[$key].Count -eq 0) { $null = $block.Remove($key) }
        }
        if (!$block.Count) { $null = $Document.Remove($platform) }
    }
}

function Get-Selectors($Document) {
    if ($Document -is [Collections.IDictionary]) {
        foreach ($key in $Document.Keys) {
            if ($key -ceq 'vmArgs') { Expand-JvmArgs $Document[$key] | Where-Object { $_ -match $script:Selector } }
            else { Get-Selectors $Document[$key] }
        }
    } elseif ($Document -is [Collections.IList]) {
        foreach ($item in $Document) { Get-Selectors $item }
    }
}

function Get-EffectiveArgs($Document) {
    Expand-JvmArgs $Document['vmArgs']
    if ($Document['windows'] -isnot [Collections.IDictionary]) { return }
    $best = [version]'0.0'
    $current = [Environment]::OSVersion.Version
    $selected = $null
    foreach ($key in $Document['windows'].Keys) {
        $version = $null
        if ([version]::TryParse($key, [ref]$version) -and $version -le $current -and $version -gt $best) {
            $best = $version
            $selected = $Document['windows'][$key]
        }
    }
    if ($selected -is [Collections.IDictionary]) { Expand-JvmArgs $selected['vmArgs'] }
}

function Test-Stock($Document) {
    $main = @(Expand-JvmArgs $Document['vmArgs'] | Where-Object { $_ -match $script:Selector -and $_.StartsWith('-XX:+') })
    if (@($main | Select-Object -Unique).Count -gt 1) { return $false }
    foreach ($platform in 'windows', 'linux', 'osx', 'macos') {
        if ($Document[$platform] -isnot [Collections.IDictionary]) { continue }
        $block = $Document[$platform]
        $base = @($main + @(Expand-JvmArgs $block['vmArgs'] | Where-Object {
            $_ -match $script:Selector -and $_.StartsWith('-XX:+')
        }))
        if (@($base | Select-Object -Unique).Count -gt 1) { return $false }
        foreach ($key in $block.Keys) {
            if ($key -ceq 'vmArgs') { continue }
            $combined = @($base + @(Get-Selectors $block[$key] | Where-Object { $_.StartsWith('-XX:+') }))
            if (@($combined | Select-Object -Unique).Count -gt 1) { return $false }
        }
    }
    return $true
}

function Get-StockBytes($Game, [byte[]]$Current) {
    $paths = @($Game.Stock, ($Game.Config + '.bak')) +
        @(Get-ChildItem -LiteralPath $Game.Backup -Filter "$script:ConfigName`_*.bak" -File -ErrorAction SilentlyContinue |
            Sort-Object Name | Select-Object -ExpandProperty FullName)
    $candidates = [Collections.Generic.List[byte[]]]::new()
    if ($null -ne $Current) { $candidates.Add($Current) }
    foreach ($path in $paths) {
        $bytes = Read-Bytes $path
        if ($null -ne $bytes) { $candidates.Add($bytes) }
    }
    foreach ($bytes in $candidates) {
        try {
            if (!(Test-Pzo $bytes) -and (Test-Stock (Read-Json $bytes $Game.Config))) { return ,$bytes }
        } catch { continue }
    }
}

function Restore-Launcher($Game, [byte[]]$Current, [byte[]]$Stock) {
    if ($null -ne $Stock) { return ,$Stock }
    $document = Read-Json $Current $Game.Config
    $managed = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($arg in ($script:Tech + @('-Xms', '-XX:+UseCompactObjectHeaders', '-XX:+EnableDynamicAgentLoading'))) {
        $null = $managed.Add((Get-OptionKey $arg))
    }
    Remove-ManagedArgs $document $managed $true
    Remove-EmptyPlatformBlocks $document
    if ($document['mainClass'] -match 'PZOEntrypoint') { $document['mainClass'] = $script:StockEntry }
    if ($document['classpath'] -is [Collections.IList]) {
        $document['classpath'] = @($document['classpath'] | Where-Object { $_ -notmatch 'PZOptimEngine\.jar' })
    }
    return ,(Encode-Json $document)
}

function Test-SteamZombieBuddy {
    $app = '(?ms)^([ \t]*)"108600"[ \t]*\r?\n\1\{(.*?)^\1\}'
    $option = '"LaunchOptions"[ \t]+"(?:\\.|[^"\r\n])*(?<=[\s"])-agentlib:zbNative(?=[=\s"])'
    foreach ($steam in Get-SteamRoots) {
        $users = Join-Path $steam 'userdata'
        foreach ($profile in (Get-ChildItem -LiteralPath $users -Directory -ErrorAction SilentlyContinue)) {
            $config = Join-Path $profile.FullName 'config\localconfig.vdf'
            if (![IO.File]::Exists($config)) { continue }
            foreach ($match in [regex]::Matches([IO.File]::ReadAllText($config), $app)) {
                if ($match.Groups[2].Value -match $option) { return $true }
            }
        }
    }
    return $false
}

function Set-Launcher($Game, $Document, $Profile, [string]$Collector, [long]$Heap) {
    $old = @(Expand-JvmArgs $Document['vmArgs'])
    $flags = $script:Collectors[$Collector].Flags
    $start = [math]::Min(1024, $Heap)
    $initial = @($old | Where-Object { $_ -cmatch '^-Xms' } | Select-Object -Last 1)
    if (!$Profile.Compat -and $initial) {
        $requested = Get-HeapMiB $initial[0]
        $oldMaximum = @($old | Where-Object { $_ -cmatch '^-Xmx' } | Select-Object -Last 1)
        $legacy = $old -ccontains '-XX:+AlwaysPreTouch' -and "$initial $oldMaximum" -cin @(
            '-Xms2048m -Xmx4096m', '-Xms3072m -Xmx6144m', '-Xms4096m -Xmx8192m',
            '-Xms4096m -Xmx12288m', '-Xms6144m -Xmx12288m', '-Xms8192m -Xmx16384m')
        if (!$legacy -and $requested -ge 1 -and $requested -le $Heap) { $start = [long]$requested }
    }
    $maximum = if ($Heap -eq 3072) { '-Xmx3g' } else { "-Xmx${Heap}m" }
    $additions = $flags + $script:Tech + @("-Xms${start}m", $maximum, '-Dzomboid.steam=1', '-Dzomboid.znetlog=1')
    if (!$Profile.Compat) { $additions += @('-XX:+AlwaysPreTouch', '-XX:+UseNUMA') }
    if ($Collector -eq 'g1') { $additions += @('-XX:InitiatingHeapOccupancyPercent=45', '-XX:G1ReservePercent=15') }
    if ($Profile.JavaMajor -ge 21) { $additions += '-XX:+EnableDynamicAgentLoading' }
    if ($Profile.JavaMajor -ge 22) { $additions += '--enable-native-access=ALL-UNNAMED' }
    $additions += '--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED'
    $paths = @('win64/', 'natives/', '.')
    foreach ($arg in $old) {
        if ($arg.StartsWith('-Djava.library.path=')) {
            $paths += @($arg.Substring(20).Split(';') | Where-Object { $_ })
        }
    }
    $additions += '-Djava.library.path=' + (($paths | Select-Object -Unique) -join ';')
    $zombie = Test-Path -LiteralPath (Join-Path $Game.Root 'ZombieBuddy.jar') -PathType Leaf
    $zombieAgent = (Test-Path -LiteralPath (Join-Path $Game.Root 'zbNative.dll') -PathType Leaf) -or
        (Test-Path -LiteralPath (Join-Path $Game.Root 'win64\zbNative.dll') -PathType Leaf)
    $steamZombie = $zombieAgent -and (Test-SteamZombieBuddy)
    if ($zombieAgent -and !$steamZombie) {
        $nativeAgent = $old | Where-Object { (Get-OptionKey $_) -ceq '-agentlib:zbNative' } | Select-Object -First 1
        $additions += if ($nativeAgent) { $nativeAgent } else { '-agentlib:zbNative' }
    }
    $managed = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($arg in ($additions + @('-XX:+AlwaysPreTouch', '-XX:+UseNUMA', '-XX:+EnableDynamicAgentLoading',
                                    '-XX:+UseCompactObjectHeaders', '-Djava.awt.headless', '-agentlib:zbNative'))) {
        $null = $managed.Add((Get-OptionKey $arg))
    }
    Remove-ManagedArgs $Document $managed $true
    Remove-EmptyPlatformBlocks $Document
    $Document['vmArgs'] = @($Document['vmArgs'] | Where-Object { $_ }) + $additions
    if ($null -ne $Document['classpath'] -and $Document['classpath'] -isnot [Collections.IList]) {
        throw 'Expected a list of launcher classpath entries.'
    }
    $cp = @($Document['classpath'] | Where-Object { $_ -and $_ -ine $script:Engine } | Select-Object -Unique)
    if ($cp -cnotcontains '.') { $cp = @('.') + $cp }
    $result = [Collections.Generic.List[string]]::new()
    foreach ($item in $cp) {
        $result.Add($item)
        if ($item -ceq '.') {
            $result.Add($script:Engine)
            if ($zombie -and $cp -cnotcontains 'ZombieBuddy.jar') { $result.Add('ZombieBuddy.jar') }
        }
    }
    if (!$result.Contains('projectzomboid.jar')) { $result.Add('projectzomboid.jar') }
    $Document['classpath'] = $result.ToArray()
    $Document['mainClass'] = $script:Entry
    return [pscustomobject]@{ ZombieBuddy = $zombie -or $zombieAgent; SteamZombieBuddy = $steamZombie }
}

function Test-Launcher($Game, $Document, [string]$Collector) {
    $selectors = @(Get-Selectors $Document)
    $expected = $script:Collectors[$Collector].Flags[0]
    if ($selectors.Count -ne 1 -or $selectors[0] -cne $expected -or $Document['vmArgs'] -cnotcontains $expected) {
        throw "Expected exactly one collector ($expected) in the launcher JSON."
    }
    $safe = @(Get-EffectiveArgs $Document | Where-Object {
        $_ -match '^(?:-XX:|-Xm|--add-exports=|--enable-native-access=)' -and
        $_ -notmatch '^-XX:(?:On|[+-]?CrashOn|LogFile|HeapDumpPath|ErrorFile|ReplayDataFile|VMOptionsFile|Flags|StartFlightRecording|DumpLoadedClassList|ArchiveClassesAtExit|\+LogCompilation)' -and
        $_ -cne '-XX:+AlwaysPreTouch'
    })
    $probe = Invoke-Java $Game $safe
    if (!$probe.Success) { throw "The bundled Java runtime rejected the reviewed JVM flags.`n$($probe.Output)" }
}

function Add-AlternativeLauncher($Game, $Document, $Files, [byte[]]$Original, [bool]$NeedsZombieAgent) {
    $argList = @(Get-EffectiveArgs $Document)
    if ($NeedsZombieAgent) { $argList += '-agentlib:zbNative' }
    $argList += @('-cp', ($Document['classpath'] -join ';'), $script:Entry.Replace('/', '.'))
    $encoded = @(foreach ($arg in $argList) {
        '"' + $arg.Replace('\', '\\').Replace('"', '\"') + '"'
    })
    $batch = @('@echo off', 'setlocal DisableDelayedExpansion', 'cd /d "%~dp0"', 'set "_JAVA_OPTIONS="',
        'set "JAVA_TOOL_OPTIONS="', 'set "JDK_JAVA_OPTIONS="',
        ('"jre64\bin\java.exe" @"%~dp0' + $script:BatchArgsName + '" %*'), 'exit /b %ERRORLEVEL%')
    $Files[$Game.BatchArgs] = $script:Utf8.GetBytes(($encoded -join "`n") + "`n")
    # Keep the original script byte-for-byte after the managed block for restoration.
    $block = $script:BatchStart + ($batch -join [Environment]::NewLine) + [Environment]::NewLine + $script:BatchEnd
    $Files[$Game.Batch] = [byte[]]($script:Utf8.GetBytes($block) + $Original)
}

function Test-EqualBytes([byte[]]$Left, [byte[]]$Right) {
    if ($null -eq $Left -or $null -eq $Right) { return ($null -eq $Left -and $null -eq $Right) }
    return $Left.Length -eq $Right.Length -and [Convert]::ToBase64String($Left) -ceq [Convert]::ToBase64String($Right)
}

function Convert-EngineRelease($Record) {
    if ($Record.draft -or !$Record.tag_name -or !$Record.published_at) { return }
    $asset = $Record.assets | Where-Object { $_.name -ceq $script:Engine -and $_.state -eq 'uploaded' } |
        Select-Object -First 1
    if (!$asset -or $asset.size -le 0 -or $asset.size -gt $script:MaxEngineBytes) { return }
    if ($asset.digest -and $asset.digest -notmatch '^sha256:[0-9a-f]{64}$') {
        throw "GitHub returned an invalid checksum for $($Record.tag_name)."
    }
    $label = if ($Record.prerelease) { "$($Record.tag_name) (prerelease)" } else { $Record.tag_name }
    [pscustomobject]@{
        Tag = $Record.tag_name; Label = $label; Published = $Record.published_at
        Size = [long]$asset.size; Digest = $asset.digest
    }
}

function Read-ReleaseMetadata([string]$Suffix) {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
    try {
        Invoke-RestMethod -Uri ($script:ReleaseApi + $Suffix) -UseBasicParsing -TimeoutSec 15 -UserAgent 'PZO-Installer'
    } catch {
        $response = $_.Exception.Response
        if ($response.StatusCode -eq 429 -or
            ($response.StatusCode -eq 403 -and
                ($response.Headers['X-RateLimit-Remaining'] -eq '0' -or $response.Headers['Retry-After']))) {
            throw 'GitHub is temporarily limiting requests for PZO versions. Wait and try again later.'
        }
        if ($response.StatusCode -eq 403) {
            throw 'Access to GitHub was denied. Your firewall or antivirus may be blocking PZO Setup. If it shows a block, allow the installer script (pzo_windows_setup.ps1) to connect to GitHub, then try again.'
        }
        throw "Could not read PZO releases from GitHub. Check your connection and try again. $($_.Exception.Message)"
    }
}

function Get-RecentEngineReleases {
    $releases = @{}
    for ($page = 1; $releases.Count -lt 5; $page++) {
        $records = Read-ReleaseMetadata "?per_page=30&page=$page"
        foreach ($record in $records) {
            $release = Convert-EngineRelease $record
            if ($release -and !$releases.ContainsKey($release.Tag)) { $releases[$release.Tag] = $release }
        }
        if ($records.Count -lt 30) { break }
    }
    $releases.Values | Sort-Object Published -Descending | Select-Object -First 5
}

function Get-EngineDownload($Release) {
    if (!$Release) {
        $Release = Convert-EngineRelease (Read-ReleaseMetadata '/latest')
        if (!$Release) { throw 'The latest GitHub release has no PZO engine. Choose another release in Advanced options.' }
    }
    $tag = [Uri]::EscapeDataString($Release.Tag)
    $request = [Net.HttpWebRequest]::Create("$script:ReleaseUrl/download/$tag/$script:Engine")
    $request.UserAgent = 'PZO-Installer'
    $request.Timeout = $request.ReadWriteTimeout = 15000
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
    $buffer = New-Object byte[] 65536
    $out = [IO.MemoryStream]::new()
    try {
        $response = $request.GetResponse()
        try {
            $body = $response.GetResponseStream()
            try {
                while (($count = $body.Read($buffer, 0, $buffer.Length)) -gt 0) {
                    if ($out.Length + $count -gt $Release.Size) { throw 'The download is larger than expected.' }
                    $out.Write($buffer, 0, $count)
                }
            } finally { $body.Dispose() }
        } finally { $response.Dispose() }
        if ($out.Length -ne $Release.Size) { throw 'The download was incomplete.' }
        $data = $out.ToArray()
        if ($Release.Digest) {
            $sha = [Security.Cryptography.SHA256]::Create()
            try { $digest = [BitConverter]::ToString($sha.ComputeHash($data)).Replace('-', '') }
            finally { $sha.Dispose() }
            if ("sha256:$digest" -ne $Release.Digest) { throw 'The download failed its GitHub checksum.' }
        }
        [pscustomobject]@{ Bytes = $data; Tag = $Release.Tag }
    } catch {
        throw "Could not download PZO $($Release.Tag) from GitHub. $($_.Exception.Message) Try again."
    } finally { $out.Dispose() }
}

function Invoke-ConfigMigration($Game) {
    if (![IO.File]::Exists($Game.Engine)) { throw 'Config Migrator requires an installed PZO engine.' }
    if (Test-GameRunning) { throw 'Close Project Zomboid before running Config Migrator.' }
    $before = Read-Bytes $Game.Config
    $result = Invoke-Java $Game @('-cp', ".;$($Game.Engine);projectzomboid.jar",
        'com.pzoptimizer.ZomboidConfigMigrator', $Game.Root) -RunClass
    if (!$result.Success -or $result.Output -match '\[ZomboidConfigMigrator\].*(\[ERROR\]|Notice checking |Non-fatal notice during startup configuration check)') {
        throw "Config Migrator failed. $($result.Output)"
    }
    return !(Test-EqualBytes $before (Read-Bytes $Game.Config))
}

function New-SetupPlan($Game, [string]$Action, [string]$Mode, $Profile, [string]$Collector,
                       [string]$MaxHeap, [bool]$Latest, [string]$AssetDirectory, $Release = $null) {
    if ($Action -notin @('install', 'update', 'repair', 'uninstall') -or !$script:Modes.Contains($Mode)) {
        throw 'Choose a valid setup action and launch mode.'
    }
    if (($Latest -or $Release) -and $Action -notin @('install', 'update')) { throw 'Choose Install or Update to download a release.' }
    $state = Get-GameState $Game
    if ($Action -ne 'install' -and !$state.Installed) { throw 'No PZO installation was found. Choose Install.' }
    $current = Read-Bytes $Game.Config
    $prefPath = Join-Path $Game.UserData $script:SettingsName
    $prefBytes = Read-Bytes $prefPath
    $stock = Get-StockBytes $Game $current
    $files = [ordered]@{}
    $notes = [Collections.Generic.List[string]]::new()
    $version = $state.Version
    $heapText = $gcName = 'Game settings'
    $currentBatch = Read-Bytes $Game.Batch
    $originalBatch = Get-StockBatch $currentBatch
    if ($Action -eq 'uninstall' -or $Mode -eq 'standard') {
        if (Test-PzoBatch $currentBatch) { $files[$Game.Batch] = $originalBatch }
        $files[$Game.BatchArgs] = $null
    } elseif (!$originalBatch.Length) {
        throw "Missing or empty $script:BatchName. Verify game files in Steam, then retry."
    }
    foreach ($relative in 'pzo_native64.dll', 'win64\pzo_native64.dll') { $files[(Join-Path $Game.Root $relative)] = $null }
    if ($Action -eq 'uninstall') {
        $Mode = 'standard'
        if ($null -eq $stock) { $notes.Add('No usable stock backup. Setup will remove PZO settings from the current launcher.') }
        $files[$Game.Config] = Restore-Launcher $Game $current $stock
        $files[$Game.Engine] = $null
        foreach ($name in 'pzo_status.json', 'pzo_telemetry.json', 'pzo_engine.log') {
            $files[(Join-Path $Game.Root $name)] = $null
        }
        foreach ($folder in @($Game.UserData, (Join-Path $Game.UserData 'Lua'))) {
            foreach ($item in (Get-ChildItem -LiteralPath $folder -Filter 'pzo_*' -File -ErrorAction SilentlyContinue)) {
                $files[$item.FullName] = $null
            }
        }
        $debug = Join-Path $Game.UserData 'debug-options.ini'
        if ([IO.File]::Exists($debug)) {
            $text = [IO.File]::ReadAllText($debug)
            foreach ($setting in 'FBORenderChunk.CorpsesInChunkTexture', 'FBORenderChunk.ItemsInChunkTexture',
                                  'Lighting.SplitUpdate', 'Threading.Lighting') {
                $text = $text.Replace("$setting=true", "$setting=false")
            }
            $files[$debug] = $script:Utf8.GetBytes($text)
        }
    } else {
        if ([IO.File]::Exists((Join-Path $Game.Root 'pzopt\agent\pzopt-agent.jar')) -or
            ($current -and $script:Utf8.GetString($current) -match 'pzopt-agent\.jar')) {
            throw 'PZ_Optimization is installed or configured. Uninstall it and clear its Steam launch option first.'
        }
        $source = $null
        if ($Action -eq 'repair') {
            $source = $Game.Engine
        } elseif (!$Latest -and !$Release) {
            foreach ($directory in @($AssetDirectory, (Join-Path $AssetDirectory 'dist'))) {
                $candidate = Join-Path $directory $script:Engine
                if ([IO.File]::Exists($candidate)) { $source = $candidate; break }
            }
        }
        if ($source) {
            $engineBytes = Read-Bytes $source
            $notes.Add("Engine package from $source.")
        } else {
            $download = Get-EngineDownload $Release
            $engineBytes = $download.Bytes
            $notes.Add("Engine package from GitHub release $($download.Tag).")
        }
        $jar = Get-JarInfo $engineBytes
        if (!$jar) {
            if ($Action -eq 'repair') { throw 'No usable installed engine was found. Choose Update to replace it.' }
            throw 'The engine package is not a valid PZO client JAR.'
        }
        $version = $jar.Version
        if (!$jar.Preserve) { $notes.Add('This engine predates preserve_gc and may change the collector on startup.') }
        if (!$Profile) { $Profile = Get-JvmSettings $Game }
        if (!$Collector) { $Collector = $Profile.Selected }
        if ($Profile.Supported -notcontains $Collector) { throw 'The selected collector is unavailable for the detected game JVM.' }
        $heap = if ($MaxHeap) { Convert-Heap $MaxHeap $Profile.Memory } else { $Profile.SelectedHeap }
        $heapText = ($heap / 1024).ToString('0.###', $script:Invariant) + ' GiB'
        $gcName = $script:Collectors[$Collector].Name
        if ($Profile.Compat) { $notes.Add('Using compatibility settings for this machine.') }
        try { $document = Read-Json $current $Game.Config }
        catch {
            if ($null -eq $stock) { throw 'Invalid launcher JSON. Verify game files in Steam, then retry.' }
            $document = Read-Json $stock $Game.Config
            $notes.Add('Rebuilding the malformed launcher JSON from its stock backup.')
        }
        $compatibility = Set-Launcher $Game $document $Profile $Collector $heap
        if ($compatibility.SteamZombieBuddy) { $notes.Add('Steam launch options supply the ZombieBuddy agent.') }
        $output = Encode-Json $document
        $roundtrip = Read-Json $output $Game.Config
        Test-Launcher $Game $roundtrip $Collector
        if ($null -ne $stock -and ![IO.File]::Exists($Game.Stock)) { $files[$Game.Stock] = $stock }
        $files[$Game.Engine] = $engineBytes
        $files[$Game.Config] = if ($Mode -eq 'alternative') { ,(Restore-Launcher $Game $current $stock) } else { ,$output }
        if ($Mode -ne 'standard') {
            Add-AlternativeLauncher $Game $roundtrip $files $originalBatch $compatibility.SteamZombieBuddy
        }
        $prefs = Get-Preference $prefBytes $prefPath
        if ($prefs['preserve_gc'] -isnot [bool] -or !$prefs['preserve_gc']) {
            $prefs['preserve_gc'] = $true
            $files[$prefPath] = Encode-Json $prefs
        }
        $notes.Add('Setup sets preserve_gc in the PZO engine settings.')
        $files[(Join-Path $Game.UserData 'Lua\pzo_status.json')] = Encode-Json @{
            optimized = $true; ram_gb = [math]::Round($Profile.Memory); g1gc = $Collector -eq 'g1'
            pretouch = !$Profile.Compat; compat_mode = $Profile.Compat
            zombiebuddy = $compatibility.ZombieBuddy; version = $version
        }
    }
    $files[$Game.LegacyBatch] = $null
    $files[[IO.Path]::ChangeExtension($Game.LegacyBatch, '.args')] = $null
    $originals = @{}
    $originals[$Game.Batch] = $currentBatch
    $originals[$Game.Config] = $current
    $originals[$prefPath] = $prefBytes
    foreach ($path in @($files.Keys)) {
        if (!$originals.ContainsKey($path)) { $originals[$path] = Read-Bytes $path }
        if (Test-EqualBytes $originals[$path] $files[$path]) { $files.Remove($path) }
    }
    [pscustomobject]@{
        Game = $Game; Action = $Action; Mode = $Mode; Version = $version; GC = $gcName
        Heap = $heapText; Files = $files; Originals = $originals; Notes = $notes.ToArray()
    }
}

function Write-SetupFile([string]$Path, [byte[]]$Bytes) {
    if ($null -eq $Bytes) { [IO.File]::Delete($Path); return }
    $directory = [IO.Path]::GetDirectoryName($Path)
    $null = [IO.Directory]::CreateDirectory($directory)
    $temp = Join-Path $directory ('.pzo-' + [guid]::NewGuid().ToString('N'))
    try {
        [IO.File]::WriteAllBytes($temp, $Bytes)
        if ([IO.File]::Exists($Path)) { [IO.File]::Replace($temp, $Path, [NullString]::Value) }
        else { [IO.File]::Move($temp, $Path) }
    } finally { if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) } }
}

function Test-GameRunning {
    if (Get-Process -Name 'ProjectZomboid64', 'ProjectZomboid32' -ErrorAction SilentlyContinue) { return $true }
    $java = Get-CimInstance Win32_Process -Filter "Name = 'java.exe' OR Name = 'javaw.exe'" -ErrorAction SilentlyContinue
    return [bool]($java | Where-Object { $_.CommandLine -match 'zombie\.gameStates\.MainScreenState|PZOEntrypoint|ProjectZomboid64_PZO\.args|pzo-launcher\.args' })
}

function Invoke-SetupPlan($Plan) {
    if (!$Plan.Files.Count) { return }
    if (Test-GameRunning) { throw 'Project Zomboid is running. Close it, then retry.' }
    $game = $Plan.Game
    $null = [IO.Directory]::CreateDirectory($game.Backup)
    $lockPath = Join-Path $game.Backup '.installer.lock'
    try { $lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'None') }
    catch [IO.IOException] { throw "Another installer is active or the installer folder is locked: $lockPath" }
    $backup = Join-Path $game.Backup ('PZO_' + [DateTime]::Now.ToString('yyyyMMdd_HHmmss_ffffff'))
    try {
        foreach ($path in $Plan.Originals.Keys) {
            if (!(Test-EqualBytes $Plan.Originals[$path] (Read-Bytes $path))) {
                throw "$path changed after review. Go back and review the installation again."
            }
        }
        $index = 0
        $records = @(foreach ($path in $Plan.Files.Keys) {
            $original = $Plan.Originals[$path]
            $name = $null
            if ($null -ne $original) {
                $name = '{0:D3}_{1}.bak' -f $index, [IO.Path]::GetFileName($path)
                Write-SetupFile (Join-Path $backup $name) $original
            }
            [pscustomobject]@{ path = $path; backup = $name }
            $index++
        })
        Write-SetupFile (Join-Path $backup 'files.json') (Encode-Json $records)
        $applied = [Collections.Generic.List[string]]::new()
        try {
            foreach ($path in $Plan.Files.Keys) {
                Write-SetupFile $path $Plan.Files[$path]
                $applied.Add($path)
            }
        } catch {
            $originalError = $_
            $applied.Reverse()
            $failures = @(foreach ($path in $applied) {
                try { Write-SetupFile $path $Plan.Originals[$path] } catch { $path }
            })
            if ($failures.Count) { throw "Rollback could not restore $($failures -join ', '). Backups: $backup" }
            throw $originalError
        }
        return $backup
    } finally { $lock.Dispose() }
}
