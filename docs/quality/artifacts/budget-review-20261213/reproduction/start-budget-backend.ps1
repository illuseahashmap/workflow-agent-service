$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$s = Get-Content config/budget-e2e-20261213.json -Raw | ConvertFrom-Json
$env:SPRING_PROFILES_ACTIVE='local'
$env:SERVER_ADDRESS='127.0.0.1'
$env:SERVER_PORT='18180'
$env:WORKFLOW_DB_URL="jdbc:postgresql://127.0.0.1:15433/$($s.businessDb)"
$env:WORKFLOW_DB_USERNAME=$s.businessUser
$env:WORKFLOW_DB_PASSWORD=$s.businessPassword
$env:WORKFLOW_MASTER_KEY_BASE64=$s.masterKey
$env:WORKFLOW_AUTH_TOKEN_SECRET=$s.tokenSecret
$env:WORKFLOW_BOOTSTRAP_ADMIN_ENABLED='true'
$env:WORKFLOW_BOOTSTRAP_ADMIN_USERNAME=$s.adminUsername
$env:WORKFLOW_BOOTSTRAP_ADMIN_PASSWORD=$s.adminPassword
$env:WORKFLOW_SELF_REGISTRATION_ENABLED='false'
$env:WORKFLOW_AUTH_COOKIE_SECURE='false'
$env:SPRING_DATA_REDIS_HOST='127.0.0.1'
$env:SPRING_DATA_REDIS_PORT='16380'
$env:MANAGEMENT_HEALTH_REDIS_ENABLED='false'
$env:WORKFLOW_AGENT_PROVIDER_ALLOW_PRIVATE_NETWORKS='false'
$env:WORKFLOW_AGENT_PROVIDER_ALLOW_HTTP='false'
$env:WORKFLOW_KNOWLEDGE_VECTOR_ENABLED='false'
$env:WORKFLOW_KNOWLEDGE_INGESTION_ENABLED='true'
$env:WORKFLOW_KNOWLEDGE_RETRIEVAL_ENABLED='true'
$env:WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_ENABLED='true'
$env:SPRING_FLYWAY_BASELINE_ON_MIGRATE='false'
$env:WORKFLOW_GRAPH_ENABLED='true'
$env:WORKFLOW_GRAPH_WORKER_TOKEN=$s.graphToken
$env:WORKFLOW_GRAPH_ARTIFACT_DIGEST=(Get-Content config/budget-graph-manifest.json -Raw | ConvertFrom-Json).artifact_digest
$env:GRAPH_MEMORY_MANIFEST=Join-Path $PSScriptRoot 'config/budget-graph-manifest.json'
$env:WORKFLOW_GRAPH_LOOPBACK_HTTP='true'
if (Get-NetTCPConnection -State Listen -LocalPort 18180,16380 -ErrorAction SilentlyContinue) { throw 'Test ports occupied; inspect before restart' }
New-Item -ItemType Directory -Force data/budget-redis-20261213 | Out-Null
$redis = Start-Process -FilePath (Join-Path $PSScriptRoot 'runtime/redis/redis-server.exe') -ArgumentList '--bind 127.0.0.1 --port 16380 --appendonly yes --dir data/budget-redis-20261213' -WindowStyle Hidden -PassThru -RedirectStandardOutput 'logs/budget-redis.out.log' -RedirectStandardError 'logs/budget-redis.err.log'
$java = Start-Process -FilePath (Join-Path $PSScriptRoot 'runtime/jdk25.0.5_1/bin/java.exe') -ArgumentList '-Xms256m -Xmx1536m -jar evaluation-v2/workflow-boot/target/workflow-boot-0.1.0-SNAPSHOT.jar' -WindowStyle Hidden -PassThru -RedirectStandardOutput 'logs/budget-backend.out.log' -RedirectStandardError 'logs/budget-backend.err.log'
Write-Output "Isolated Redis PID $($redis.Id), Java PID $($java.Id), backend port 18180"
