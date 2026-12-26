param([int]$parentId)
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
  $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Await($op, $type) { $t = $asTask.MakeGenericMethod($type).Invoke($null, @($op)); $t.Wait() | Out-Null; $t.Result }
$mt = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager,Windows.Media.Control,ContentType=WindowsRuntime]
$pt = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties,Windows.Media.Control,ContentType=WindowsRuntime]
$manager = Await ($mt::RequestAsync()) $mt
while (Get-Process -Id $parentId -ErrorAction SilentlyContinue) {
  try {
    $s = $manager.GetSessions() | Where-Object { $_.SourceAppUserModelId -like '*Spotify*' } | Select-Object -First 1
    if ($s) {
      $p = Await ($s.TryGetMediaPropertiesAsync()) $pt
      $tl = $s.GetTimelineProperties()
      $playing = [int]($s.GetPlaybackInfo().PlaybackStatus.ToString() -eq 'Playing')
      $pos = $tl.Position.TotalMilliseconds
      if ($playing) { $pos += ([DateTimeOffset]::Now - $tl.LastUpdatedTime).TotalMilliseconds }
      if ($p.Title) { [Console]::WriteLine("PLAY`t$($p.Title)`t$($p.Artist)`t$([long]$pos)`t$playing") }
    }
  } catch { [Console]::WriteLine("ERR $($_.Exception.Message)") }
  Start-Sleep -Milliseconds 500
}
