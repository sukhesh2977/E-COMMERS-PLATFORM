$env:Path = "$PSScriptRoot\jdk-21.0.6+7\bin;" + $env:Path
Write-Host "========================================================" -ForegroundColor DarkRed
Write-Host " [SOLASTA] STREETWEAR - JAVA BACKEND (JDK 21)" -ForegroundColor Red
Write-Host " Running on: http://localhost:3000" -ForegroundColor Green
Write-Host "========================================================" -ForegroundColor DarkRed
java Server.java

