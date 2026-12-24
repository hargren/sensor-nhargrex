# Rebuilds and redeploys the sensors admin page (Cloud Run service sensors-admin). Run from PowerShell,
# not Git Bash: Git Bash rewrites the "/projects/..." value below into a Windows path.
# Only the files in .gcloudignore are uploaded. ALLOWED_EMAILS was set once at setup and is kept.
$ErrorActionPreference = "Stop"
$P = "sensors-nhargrex"
gcloud run deploy sensors-admin --source $PSScriptRoot --region us-west1 --project $P `
  --build-service-account "projects/$P/serviceAccounts/sensors-admin-builder@$P.iam.gserviceaccount.com" `
  --service-account "sensors-admin@$P.iam.gserviceaccount.com" --no-allow-unauthenticated `
  --update-env-vars "IAP_AUDIENCE=/projects/720939855604/locations/us-west1/services/sensors-admin,GOOGLE_CLOUD_PROJECT=$P" `
  --memory 256Mi --cpu 1 --max-instances 1 --min-instances 0 --concurrency 10 --timeout 60 -q
