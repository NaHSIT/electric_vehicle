$client = New-Object System.Net.Sockets.TcpClient
$hostName = if ($env:VEHICLE_TCP_HOST) { $env:VEHICLE_TCP_HOST } else { "127.0.0.1" }
$port = if ($env:VEHICLE_TCP_PORT) { [int]$env:VEHICLE_TCP_PORT } else { 5011 }
$client.Connect($hostName, $port)
$stream = $client.GetStream()
$encoding = [System.Text.Encoding]::UTF8
$payload = $encoding.GetBytes("config,gps,ok,E,112.9300000,N,28.1700000`r`n")
while ($true) {
    $stream.Write($payload, 0, $payload.Length)
    Write-Output ("DTU_SIM_SENT " + (Get-Date -Format o))
    Start-Sleep -Seconds 20
}
