# TESTING.md — Panduan Lengkap Pengujian GearRent Cloud Capstone

Dokumen ini disusun berurutan dari pengujian lokal, verifikasi platform & GitOps, uji API & security, observability (Prometheus/Grafana), reliability/recovery, hingga pengukuran kapasitas.

> **Catatan Port & Shell:**
> - **Kubernetes (`k3d` Ingress):** `http://capstone.localhost:8088` *(dipakai untuk uji integrasi end-to-end & direkam Prometheus/Grafana)*.
> - **Mode Coding Lokal (`quarkus:dev`):** `http://localhost:8080` *(tidak di-scrape Prometheus)*.
> - **Pengguna Fish shell:** tersedia blok khusus **Fish** di bawah; atau jalankan `bash` terlebih dahulu jika ingin langsung menjalankan seluruh blok `bash`.

---

## 1. Automated Test Suite (`./mvnw -B verify`)

Suite otomatis berjalan dengan H2 in-memory (`%test`) dan random HTTP test port (`0`).

```bash
# Linux / macOS (Bash & Fish)
cd app && ./mvnw -B verify
```

```powershell
# Windows PowerShell (pastikan JAVA_HOME mengarah ke JDK 21+)
cd app; .\mvnw.cmd -B verify
```

**Cakupan 14 Test (`Tests run: 14, Failures: 0, Errors: 0`):**
- `GreetingResourceTest` (1): Endpoint dasar aplikasi.
- `ReservationWorkflowTest` (1): Siklus lengkap reservasi → approve → handover → upload/download foto inspeksi → return → late return / damage → maintenance resolve.
- `AvailabilityAndConcurrencyTest` (3): Cek ketersediaan tanggal, penolakan double booking, dan deadlock-safe multi-unit locking (`PESSIMISTIC_WRITE`).
- `TenantIsolationAndRoleTest` (3): Isolasi tenant dan RBAC pada mode header-trust (`%test`).
- `ObservabilityMetricsTest` (1): Validasi metrik `/q/metrics` (`http_server_requests_seconds_bucket` & `agroal_*`).
- `OidcSecurityTest` (2): Validasi JWT OIDC (`gearrent.auth.trust-headers=false`), penolakan spoofed headers (`401`/`403`), isolasi antar-operator lintas tenant, dan multi-tenant admin via `OidcWiremockTestResource`.
- `EquipmentValidationTest` (1): Penolakan status unit tidak valid (`400 Bad Request`) dan normalisasi status valid pada `PUT /api/equipments/{id}`.
- `MinioPhotoStorageServiceTest` (2): Penandatanganan AWS SigV4, pembuatan bucket otomatis satu kali, round-trip upload/download byte foto, serta penolakan `404` dan *path traversal* (`400`).

---

## 2. Verifikasi Platform Kubernetes & GitOps (M3 & M4)

Sebelum mengetes endpoint live, pastikan kluster `k3d`, kedua pod aplikasi, PodDisruptionBudget, dan sinkronisasi Argo CD sudah sehat:

```bash
kubectl get nodes -o wide
kubectl -n capstone get all,ingress,pdb
kubectl -n capstone get pods -o wide
kubectl -n argocd get applications.argoproj.io
curl -sf http://capstone.localhost:8088/q/health/live
curl -sf http://capstone.localhost:8088/q/health/ready
```

Pastikan `capstone-app` di Argo CD berstatus **`Synced` & `Healthy`**, **2/2 pod** berstatus `1/1 Running` (tersebar di node `server-0` dan `agent-0`), dan `/q/health/ready` mengembalikan `"status": "UP"`.

---

## 3. Ambil Token Keycloak (Prasyarat Uji API `:8088`)

Pada runtime (`gearrent.auth.trust-headers=false`), seluruh endpoint `/api/*` wajib memakai **Bearer JWT** dari Keycloak (`http://127.0.0.1:8081`, realm `capstone`, client `capstone-app`).

| Username | Password | Role | Tenant Group |
| :--- | :--- | :--- | :--- |
| `usera` | `usera` | `user` | `tenant-a` |
| `userb` | `userb` | `user` | `tenant-b` |
| `operator` | `operator` | `operator` | `tenant-a` |
| `operatorb` | `operatorb` | `operator` | `tenant-b` |
| `appadmin` | `appadmin` | `admin` | `tenant-a`, `tenant-b` |

**Linux / macOS (Bash):**
```bash
KC="http://127.0.0.1:8081/realms/capstone/protocol/openid-connect/token"
get_token() {
  curl -fsS -X POST "$KC" -d "client_id=capstone-app" -d "grant_type=password" \
    -d "username=$1" -d "password=$1" | jq -r '.access_token'
}

TOK_USERA=$(get_token usera)
TOK_USERB=$(get_token userb)
TOK_OP_A=$(get_token operator)
TOK_OP_B=$(get_token operatorb)
TOK_ADMIN=$(get_token appadmin)

# Token disimpan ke variabel; tampilkan jika ingin disalin ke Swagger UI:
echo "$TOK_USERA"
echo "$TOK_OP_A"
```

**Linux / macOS (Fish shell):**
```fish
set KC "http://127.0.0.1:8081/realms/capstone/protocol/openid-connect/token"
function get_token
  curl -fsS -X POST "$KC" -d "client_id=capstone-app" -d "grant_type=password" \
    -d "username=$argv[1]" -d "password=$argv[1]" | jq -r '.access_token'
end

set TOK_USERA (get_token usera)
set TOK_USERB (get_token userb)
set TOK_OP_A (get_token operator)
set TOK_OP_B (get_token operatorb)
set TOK_ADMIN (get_token appadmin)

# Token disimpan ke variabel; tampilkan jika ingin disalin ke Swagger UI:
echo $TOK_USERA
echo $TOK_OP_A
```

**Windows (PowerShell):**
```powershell
function Get-KeycloakToken($User) {
  $resp = Invoke-RestMethod -Method Post `
    -Uri "http://127.0.0.1:8081/realms/capstone/protocol/openid-connect/token" `
    -Body @{ client_id="capstone-app"; grant_type="password"; username=$User; password=$User }
  return $resp.access_token
}

$TokUserA = Get-KeycloakToken "usera"
$TokUserB = Get-KeycloakToken "userb"
$TokOpA   = Get-KeycloakToken "operator"
$TokOpB   = Get-KeycloakToken "operatorb"
$TokAdmin = Get-KeycloakToken "appadmin"

# Token disimpan ke variabel; tampilkan jika ingin disalin ke Swagger UI:
$TokUserA
$TokOpA
```

---

## 4. Uji Workflow Bisnis End-to-End (M2)

Menguji alur bisnis inti: cek unit tersedia → buat reservasi → approve → handover → return → ringkasan laporan `tenant-a`.

**Langkah 1 & 2 — Cek unit & buat reservasi (`usera`):**
```bash
# Bash: gunakan RES_ID=$(...) | Fish: ganti baris set dengan `set RES_ID (...)`
curl -sf -H "Authorization: Bearer $TOK_USERA" \
  "http://capstone.localhost:8088/api/equipments/available?startDate=2026-12-10&endDate=2026-12-12"

RES_ID=$(curl -sf -X POST "http://capstone.localhost:8088/api/reservations" \
  -H "Authorization: Bearer $TOK_USERA" \
  -H "Content-Type: application/json" \
  -d '{"customerName":"Budi","customerEmail":"budi@example.com","equipmentIds":[1],"startDate":"2026-12-10","endDate":"2026-12-12","notes":"Liputan event"}' \
  | jq -r '.id')
echo "Created reservation ID: $RES_ID"
```

```fish
# Jika memakai Fish shell, pakai baris ini untuk menyimpan RES_ID:
set RES_ID (curl -sf -X POST "http://capstone.localhost:8088/api/reservations" \
  -H "Authorization: Bearer $TOK_USERA" \
  -H "Content-Type: application/json" \
  -d '{"customerName":"Budi","customerEmail":"budi@example.com","equipmentIds":[1],"startDate":"2026-12-10","endDate":"2026-12-12","notes":"Liputan event"}' \
  | jq -r '.id')
echo "Created reservation ID: $RES_ID"
```

**Langkah 3 & 4 — Approve, handover, return, & laporan (`operator`, kompatibel Bash & Fish):**
```bash
curl -sf -X PUT -H "Authorization: Bearer $TOK_OP_A" "http://capstone.localhost:8088/api/reservations/$RES_ID/approve"
curl -sf -X POST -H "Authorization: Bearer $TOK_OP_A" -H "Content-Type: application/json" \
  -d '{"accessoriesComplete":true,"conditionNotes":"Unit normal saat serah terima"}' \
  "http://capstone.localhost:8088/api/reservations/$RES_ID/handover"
curl -sf -X POST -H "Authorization: Bearer $TOK_OP_A" -H "Content-Type: application/json" \
  -d '{"actualReturnDate":"2026-12-12","hasDamage":false,"accessoriesComplete":true,"conditionNotes":"Kembali lengkap dan baik"}' \
  "http://capstone.localhost:8088/api/reservations/$RES_ID/return"
curl -sf -H "Authorization: Bearer $TOK_OP_A" "http://capstone.localhost:8088/api/reports/summary" | jq .
```

---

## 5. Uji Observability, Prometheus, & Dashboard Grafana SLO (M5)

### A. Nyalakan Stack & Cek Metrik Mentah
```bash
curl -sf http://capstone.localhost:8088/q/metrics | grep -E "http_server_requests_seconds|agroal_" | head -n 20
./scripts/up-observability.sh   # Windows: .\scripts\up-observability.ps1
```
Buka `http://127.0.0.1:9090/targets` → pastikan job **`capstone-app`** (`http://k3d-capstone-serverlb:80/q/metrics`, interval `10s`) berstatus **`UP`**.

### B. Generate Traffic ke `:8088` untuk Menguji Panel Grafana
Micrometer baru mencatat route HTTP setelah ada request masuk, dan query `rate()`/`increase()` Prometheus butuh minimal **2 siklus scrape (`>= 20 detik`)** agar grafik muncul. Kirim traffic campuran (`200` + `403`) ke port **`8088`**:

**Linux / macOS (Bash):**
```bash
for i in $(seq 1 15); do
  curl -sf -H "Authorization: Bearer $TOK_OP_A" http://capstone.localhost:8088/api/equipments > /dev/null
  curl -sf -H "Authorization: Bearer $TOK_OP_A" http://capstone.localhost:8088/api/reports/summary > /dev/null
  curl -s -o /dev/null -H "Authorization: Bearer $TOK_USERA" http://capstone.localhost:8088/api/reports/summary
  sleep 2
done
```

**Linux / macOS (Fish shell):**
```fish
for i in (seq 1 15)
  curl -sf -H "Authorization: Bearer $TOK_OP_A" http://capstone.localhost:8088/api/equipments > /dev/null
  curl -sf -H "Authorization: Bearer $TOK_OP_A" http://capstone.localhost:8088/api/reports/summary > /dev/null
  curl -s -o /dev/null -H "Authorization: Bearer $TOK_USERA" http://capstone.localhost:8088/api/reports/summary
  sleep 2
end
```

**Windows (PowerShell):**
```powershell
1..15 | ForEach-Object {
  Invoke-RestMethod -Uri "http://capstone.localhost:8088/api/equipments" -Headers @{ Authorization = "Bearer $TokOpA" } | Out-Null
  Invoke-RestMethod -Uri "http://capstone.localhost:8088/api/reports/summary" -Headers @{ Authorization = "Bearer $TokOpA" } | Out-Null
  curl.exe -s -o NUL -H "Authorization: Bearer $TokUserA" http://capstone.localhost:8088/api/reports/summary
  Start-Sleep -Seconds 2
}
```

### C. Verifikasi Panel Dashboard Grafana (`GearRent - Service Overview & SLO`)
1. Buka `http://127.0.0.1:3000/d/gearrent-overview/gearrent-service-overview-and-slo` (login `admin`/`admin`).
2. Atur time range ke **`Last 5 minutes`** dan auto-refresh **`5s`**.
3. Periksa seluruh panel utama:
   - **Target Health (`up`):** Bernilai **`UP` (1)**.
   - **HTTP Request Rate & HTTP Request Rate by Route & Status:** Kurva `/api/equipments` (`200`), `/api/reports/summary` (`200` & `403`) naik sesuai traffic.
   - **5xx Error Rate (`SLO < 1%`):** Bernilai `0%` (hijau).
   - **p95 Latency (`SLO <= 2s`) & Request Latency Percentiles (`p50 & p95`):** Terukur di bawah batas `2s`.
   - **HTTP Requests by Outcome (5m window):** Pemisahan `SUCCESS` (`2xx`) dan `CLIENT_ERROR` (`4xx` dari uji `403`).
   - **Runtime & DB Panels:** `DB Active Connections` & `PostgreSQL Agroal Connection Pool`, `JVM Heap Memory`, `CPU Usage (%)`, dan `Vert.x Worker Pool` menampilkan metrik aktif.

> **Jika Grafik Grafana Masih `No data` / `0`:** pastikan traffic dikirim ke port **`8088`** (bukan `8080`), target Prometheus **`UP`**, tunggu >= 20 detik, dan rentang waktu di **`Last 5 minutes`**.
> **Catatan Multi-Replica (`replicas: 2`):** Prometheus men-scrape via `k3d-capstone-serverlb:80/q/metrics`, sehingga setiap siklus scrape (`10s`) dapat mengenai pod yang berbeda secara bergantian. Untuk lab lokal hal ini cukup sebagai pengamatan layanan; metrik teragregasi penuh memerlukan *pod discovery* per-pod.

---

## 6. Uji Security, IAM OIDC, & Vulnerability Scan (M6)

### A. Uji Positif & Negatif via `curl` (kompatibel Bash & Fish)
```bash
# 1. Negatif (401) — Tanpa token, header spoof tanpa token, dan token palsu
curl -s -o /dev/null -w "no-token: %{http_code}\n" http://capstone.localhost:8088/api/equipments
curl -s -o /dev/null -w "spoof-header: %{http_code}\n" -H "X-Tenant-Id: tenant-a" -H "X-User-Role: admin" http://capstone.localhost:8088/api/equipments
curl -s -o /dev/null -w "bad-jwt: %{http_code}\n" -H "Authorization: Bearer invalid.jwt.token" http://capstone.localhost:8088/api/equipments

# 2. Positif (200) — Customer tenant-a membaca daftar unit tenant-a
curl -s -H "Authorization: Bearer $TOK_USERA" http://capstone.localhost:8088/api/equipments

# 3. Negatif RBAC (403) — Role user mengakses endpoint operator/admin
curl -s -o /dev/null -w "user-report: %{http_code}\n" -H "Authorization: Bearer $TOK_USERA" http://capstone.localhost:8088/api/reports/summary

# 4. Negatif Anti-Spoofing (403) — usera memaksa header X-Tenant-Id: tenant-b
curl -s -o /dev/null -w "spoof-tenant: %{http_code}\n" -H "Authorization: Bearer $TOK_USERA" -H "X-Tenant-Id: tenant-b" http://capstone.localhost:8088/api/equipments

# 5. Negatif Lintas Tenant (403) — operatorb (tenant-b) mengakses aset ID 1 (tenant-a)
curl -s -o /dev/null -w "cross-tenant: %{http_code}\n" -H "Authorization: Bearer $TOK_OP_B" http://capstone.localhost:8088/api/equipments/1

# 6. Positif Multi-Tenant Admin (200) & Negatif Tenant Tidak Terdaftar (403)
curl -s -H "Authorization: Bearer $TOK_ADMIN" -H "X-Tenant-Id: tenant-b" http://capstone.localhost:8088/api/reports/summary
curl -s -o /dev/null -w "admin-invalid-tenant: %{http_code}\n" -H "Authorization: Bearer $TOK_ADMIN" -H "X-Tenant-Id: tenant-c" http://capstone.localhost:8088/api/reports/summary
```

### B. Uji Visual via Swagger UI
1. Buka `http://capstone.localhost:8088/q/swagger-ui/`.
2. Klik **Authorize** (`bearerAuth`), tempel token `$TOK_USERA` atau `$TOK_OP_A`, lalu **Authorize** → **Close**.
3. Jalankan `GET /api/equipments` (harus `200 OK`) dan coba `GET /api/reports/summary` memakai token `usera` (harus `403 Forbidden`).

### C. Verifikasi Secret & Vulnerability Scan (Trivy)
```bash
# Pastikan Secret DB ada di cluster (tanpa menampilkan isi password di evidence)
kubectl -n capstone get secret capstone-app-secret

# Scan image lokal secara manual (opsional; otomatis berjalan di Gitea CI)
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v trivy-cache:/root/.cache \
  aquasec/trivy:0.76.0 image --timeout 15m --severity HIGH,CRITICAL --exit-code 0 \
  localhost:5001/student/capstone-app:latest
```

---

## 7. Uji Reliability, Self-Healing, & Backup/Restore (M7)

### A. Pod Failure, Zero-Downtime Multi-Pod, & Self-Healing Kubernetes
Dengan `replicas: 2`, `PodDisruptionBudget` (`minAvailable: 1`), dan `podAntiAffinity`, menghapus 1 pod tidak memutus layanan:

```bash
# 1. Jalankan loop request di terminal terpisah (atau background) sambil menghapus 1 pod
POD_ONE=$(kubectl -n capstone get pods -l app=capstone-app -o jsonpath='{.items[0].metadata.name}')
(for i in $(seq 1 20); do
  code=$(curl -s -o /dev/null -w "%{http_code}" http://capstone.localhost:8088/q/health/ready)
  echo "$(date +%H:%M:%S) ready=$code"
  sleep 1
done) &

kubectl -n capstone delete pod "$POD_ONE"
kubectl -n capstone wait --for=condition=Ready pod -l app=capstone-app --timeout=120s
wait
```

Pastikan seluruh baris output `ready=...` tetap **`200`** selama proses recreate pod berlangsung.

### A2. Persistensi Foto Inspeksi Lintas Pod (MinIO S3)
```bash
# Ambil ID inspeksi handover setelah langkah handover di Bagian 4 (atau ganti INSP_ID=1)
INSP_ID=1
printf '\x89PNG\r\n\x1a\nGEARRENT-MINIO-CHECK' > /tmp/check-photo.png

curl -sf -X POST "http://capstone.localhost:8088/api/inspections/$INSP_ID/photo?filename=check.png" \
  -H "Authorization: Bearer $TOK_OP_A" \
  -H "Content-Type: image/png" \
  --data-binary @/tmp/check-photo.png | jq '{id, photoBucket, photoObjectKey, photoSizeBytes}'

# Unduh berulang kali (di-load-balance ke kedua pod) dan pastikan tetap 200 OK
for i in $(seq 1 6); do
  code=$(curl -s -o /tmp/downloaded-photo.png -w "%{http_code}" \
    -H "Authorization: Bearer $TOK_USERA" \
    "http://capstone.localhost:8088/api/inspections/$INSP_ID/photo")
  echo "attempt $i -> HTTP $code ($(wc -c < /tmp/downloaded-photo.png) bytes)"
done
rm -f /tmp/check-photo.png /tmp/downloaded-photo.png
```

### B. Backup & Validasi Restore PostgreSQL (Terisolasi)
```bash
# 1. Cek jumlah data sebelum backup
docker exec capstone-postgres psql -U capstone -d capstone -c "SELECT count(*) AS equipments FROM equipment_units; SELECT count(*) AS reservations FROM reservations;"

# 2. Buat backup & validasi restore ke database capstone_restore_validation
./scripts/backup-postgres.sh
# Bash: LATEST_DUMP=$(ls -t backups/*.dump | head -n 1)
# Fish: set LATEST_DUMP (ls -t backups/*.dump | head -n 1)
ls -lh "$LATEST_DUMP"
./scripts/restore-postgres-validation.sh "$LATEST_DUMP"

# 3. Bandingkan jumlah data di database hasil restore
docker exec capstone-postgres psql -U capstone -d capstone_restore_validation -c "SELECT count(*) AS equipments FROM equipment_units; SELECT count(*) AS reservations FROM reservations;"
```

```powershell
# Backup & validasi restore di Windows PowerShell (5.1 maupun 7+)
.\scripts\backup-postgres.ps1
$latestDump = (Get-ChildItem backups\*.dump | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
.\scripts\restore-postgres-validation.ps1 $latestDump
```

---

## 8. Pengukuran Kapasitas, Load Test, & FinOps (M8)

Referensi lengkap dan baseline laporan tersedia di [docs/capacity/README.md](docs/capacity/README.md) dan [docs/capacity/REPORT.md](docs/capacity/REPORT.md).

### A. Cek Resource Pod Aktif & Unit Test Perhitungan M8
```bash
# Cek pemakaian CPU/RAM aktual pod vs requests/limits (100m/256Mi – 500m/512Mi)
kubectl -n capstone top pods
kubectl -n capstone describe deploy capstone-app | grep -A 6 "Limits:"

# Jalankan unit test matematika kapasitas & FinOps (6 tests)
python3 -m unittest discover -s tests -p test_capacity.py -v
```

### B. Load Test & Sampling Metrics API dengan JWT (`scripts/capacity.py`)
Gunakan `--token-file` (disimpan di luar repo, misalnya `/tmp/gearrent-token.txt`) karena runtime terbaru mewajibkan Bearer JWT Keycloak. *(Catatan: access token Keycloak default berlaku 5 menit / `300s`, sedangkan total tiga fase adalah `60s + 120s + 120s` ditambah jeda antar-fase; karena itu perintah di bawah me-refresh `/tmp/gearrent-token.txt` sebelum setiap fase agar fase terakhir tidak terkena `401`.)*

**Linux / macOS (Bash):**
```bash
# 1. Helper untuk memperbarui access token operator sementara di /tmp
refresh_token() {
  curl -fsS -X POST "http://127.0.0.1:8081/realms/capstone/protocol/openid-connect/token" \
    -d "client_id=capstone-app" -d "grant_type=password" -d "username=operator" -d "password=operator" \
    | jq -r '.access_token' > /tmp/gearrent-token.txt
}

# 2. Jalankan 3 fase pengukuran pada kluster k3d-capstone (refresh token tiap fase)
SRC_SHA=$(git rev-parse HEAD)
OUT_DIR="/tmp/m8-jwt-run"
rm -rf "$OUT_DIR"

refresh_token
python3 scripts/capacity.py --kubeconfig "$HOME/.kube/config" --context k3d-capstone \
  --namespace capstone --deployment capstone-app --selector app=capstone-app \
  --url http://127.0.0.1:8088 --host capstone.localhost --source "$SRC_SHA" \
  --executor "Local k3d JWT test" --token-file /tmp/gearrent-token.txt \
  --workers 0 --seconds 60 --sample-seconds 15 --out "$OUT_DIR/idle"

refresh_token
python3 scripts/capacity.py --kubeconfig "$HOME/.kube/config" --context k3d-capstone \
  --namespace capstone --deployment capstone-app --selector app=capstone-app \
  --url http://127.0.0.1:8088 --host capstone.localhost --source "$SRC_SHA" \
  --executor "Local k3d JWT test" --token-file /tmp/gearrent-token.txt \
  --workers 2 --seconds 120 --sample-seconds 15 --out "$OUT_DIR/load-2"

refresh_token
python3 scripts/capacity.py --kubeconfig "$HOME/.kube/config" --context k3d-capstone \
  --namespace capstone --deployment capstone-app --selector app=capstone-app \
  --url http://127.0.0.1:8088 --host capstone.localhost --source "$SRC_SHA" \
  --executor "Local k3d JWT test" --token-file /tmp/gearrent-token.txt \
  --workers 8 --seconds 120 --sample-seconds 15 --out "$OUT_DIR/load-8"

# 3. Hapus file token sementara setelah selesai
rm -f /tmp/gearrent-token.txt
```

**Linux / macOS (Fish shell):**
```fish
# 1. Helper untuk memperbarui access token operator sementara di /tmp
function refresh_token
  curl -fsS -X POST "http://127.0.0.1:8081/realms/capstone/protocol/openid-connect/token" \
    -d "client_id=capstone-app" -d "grant_type=password" -d "username=operator" -d "password=operator" \
    | jq -r '.access_token' > /tmp/gearrent-token.txt
end

# 2. Jalankan 3 fase pengukuran pada kluster k3d-capstone (refresh token tiap fase)
set SRC_SHA (git rev-parse HEAD)
set OUT_DIR "/tmp/m8-jwt-run"
rm -rf "$OUT_DIR"

refresh_token
python3 scripts/capacity.py --kubeconfig "$HOME/.kube/config" --context k3d-capstone \
  --namespace capstone --deployment capstone-app --selector app=capstone-app \
  --url http://127.0.0.1:8088 --host capstone.localhost --source "$SRC_SHA" \
  --executor "Local k3d JWT test" --token-file /tmp/gearrent-token.txt \
  --workers 0 --seconds 60 --sample-seconds 15 --out "$OUT_DIR/idle"

refresh_token
python3 scripts/capacity.py --kubeconfig "$HOME/.kube/config" --context k3d-capstone \
  --namespace capstone --deployment capstone-app --selector app=capstone-app \
  --url http://127.0.0.1:8088 --host capstone.localhost --source "$SRC_SHA" \
  --executor "Local k3d JWT test" --token-file /tmp/gearrent-token.txt \
  --workers 2 --seconds 120 --sample-seconds 15 --out "$OUT_DIR/load-2"

refresh_token
python3 scripts/capacity.py --kubeconfig "$HOME/.kube/config" --context k3d-capstone \
  --namespace capstone --deployment capstone-app --selector app=capstone-app \
  --url http://127.0.0.1:8088 --host capstone.localhost --source "$SRC_SHA" \
  --executor "Local k3d JWT test" --token-file /tmp/gearrent-token.txt \
  --workers 8 --seconds 120 --sample-seconds 15 --out "$OUT_DIR/load-8"

# 3. Hapus file token sementara setelah selesai
rm -f /tmp/gearrent-token.txt
```

### C. Generate Worksheet & Ringkasan Visual (`scripts/capacity_report.py`)
Pastikan seluruh tiga fase (`idle/results.json`, `load-2/results.json`, dan `load-8/results.json`) selesai dengan `--source` commit dan image container yang sama sebelum menjalankan `capacity_report.py`. Jika sempat terputus di tengah jalan, bersihkan `/tmp/m8-jwt-run` lalu jalankan ulang ketiga fase dari awal.

```bash
# Bangun worksheet & JPG dari 3 folder fase (idle, load-2, load-8)
python3 scripts/capacity_report.py --results /tmp/m8-jwt-run \
  --model docs/capacity/cost-assumptions.json \
  --report /tmp/m8-jwt-run/REPORT.md \
  --jpg /tmp/m8-jwt-run/baseline-summary.jpg
```

### D. Demo FinOps: Asumsi, Biaya Bulanan, dan Unit Cost

Jalankan dari **root repo** di Linux. Perintah bagian D kompatibel dengan **Bash dan Fish**; membutuhkan `python3`, tanpa menyalakan cluster atau memakai token. Perhitungan memakai fungsi `cost_model()` yang juga dipakai laporan dan unit test.

**1. Tampilkan asumsi yang digunakan:**

```bash
python3 -m json.tool docs/capacity/cost-assumptions.json
```

Model ini **ilustrasi provider-neutral**, bukan harga vendor atau tagihan cloud aktual. Nilai pada file saat panduan ditulis:

| Komponen | Asumsi | Perhitungan bulanan |
|---|---|---|
| CPU VM | 2 vCPU; Rp1.000/vCPU-jam | 2 × 1.000 × 720 = Rp1.440.000 |
| Memori VM | 4 GiB; Rp100/GiB-jam | 4 × 100 × 720 = Rp288.000 |
| Storage | 20 GiB; Rp500/GiB-bulan | 20 × 500 = Rp10.000 |
| Biaya tetap tambahan | Rp0/bulan | Rp0 |
| **Total** | **720 jam/bulan** | **Rp1.738.000/bulan** |

Storage sudah bertarif per bulan, jadi **tidak dikalikan 720**. Angka 720 adalah asumsi bulan 30 hari, bukan seluruh bulan kalender. Jika file asumsi diubah, gunakan output perhitungan terbaru; tabel di atas hanya contoh dari model tersebut.

**2. Hitung langsung melalui fungsi project:**

```bash
python3 -c 'import json, sys; sys.path.insert(0, "scripts"); from capacity import cost_model; m=json.load(open("docs/capacity/cost-assumptions.json")); print(json.dumps(cost_model(m), indent=2))'
```

Output yang diharapkan **untuk asumsi di atas**:

```json
{
  "monthly_total_idr": 1738000,
  "idr_per_1000_successful_requests": 17380.0
}
```

Rumus:

```text
Biaya bulanan = jam × (vCPU × tarif CPU/jam + GiB RAM × tarif RAM/jam)
                + GiB storage × tarif storage/bulan + biaya tetap

Biaya per 1.000 request sukses = biaya bulanan / request sukses bulanan × 1.000
                              = 1.738.000 / 100.000 × 1.000
                              = Rp17.380
```

`monthly_successful_requests=100000` adalah **asumsi volume bulanan**, bukan hasil load test. Jangan langsung mengalikan RPS uji singkat menjadi volume sebulan. Pembaginya request **sukses**, bukan seluruh percobaan. Request yang timeout atau gagal tetap bisa memakai resource, tetapi tidak menambah pembagi sukses.

**3. Tunjukkan pengaruh volume terhadap unit cost:**

```bash
python3 -c '
import json, sys
sys.path.insert(0, "scripts")
from capacity import cost_model
m = json.load(open("docs/capacity/cost-assumptions.json"))
print("Volume sukses/bulan | IDR/bulan | IDR/1.000 sukses")
for volume in (50000, 100000, 200000):
    scenario = dict(m, monthly_successful_requests=volume)
    cost = cost_model(scenario)
    print(volume, cost["monthly_total_idr"], cost["idr_per_1000_successful_requests"], sep=" | ")
'
```

Dengan VM/tarif yang sama, hasil ilustratif:

| Request sukses/bulan | Biaya bulanan | Biaya/1.000 request sukses |
|---|---|---|
| 50.000 | Rp1.738.000 | Rp34.760 |
| 100.000 | Rp1.738.000 | Rp17.380 |
| 200.000 | Rp1.738.000 | Rp8.690 |

Skenario hanya mengubah volume di memori; file model tidak berubah. Unit cost turun karena biaya VM dibagi lebih banyak request sukses. **Belum membuktikan VM mampu melayani volume itu**, dan biaya nyata bisa meningkat jika perlu VM tambahan atau tarif berbasis pemakaian.

### E. Hubungkan FinOps dengan Resource dan Grafana

```bash
# Bash dan Fish; pakai namespace/deployment Linux yang sama dengan bagian A/B
kubectl -n capstone top pods
kubectl -n capstone get deployment capstone-app -o jsonpath='{.spec.template.spec.containers[*].resources}'
echo
```

1. Baca CPU/RAM saat idle dan saat beban dari bagian B. Buka Grafana untuk melihat traffic, error, dan latency pada periode yang sama.
2. Bandingkan maksimum **yang tersampel** dengan requests/limits aktual. `100m` berarti 0,1 CPU; `500m` berarti 0,5 CPU. CPU/RAM boleh melewati requests, tetapi limit tetap perlu diperhatikan.
3. Hitung headroom CPU: `(limit CPU m - maksimum CPU m) / limit CPU m × 100%`. Memori memakai rumus sama dengan satuan MiB. Headroom ini sisa terhadap limit pada sampel tersebut, bukan jaminan kapasitas tambahan atau jumlah pengguna maksimum.
4. Panel **JVM Heap Memory** hanya sebagian memori proses. Panel **CPU Usage (%)** memakai metrics proses/sistem; jangan langsung menyamakannya dengan persentase limit CPU pod. Gunakan Metrics API dari script atau `kubectl top` untuk pemakaian pod.
5. Jika ada timeout/503 atau latency buruk, layanan belum bisa disebut stabil walaupun pemakaian di bawah limit. p95 client pada `capacity.py` hanya menghitung respons 2xx. Timeout client dan 503 dari Ingress bisa tidak muncul pada metrics aplikasi di Grafana.
6. Ajukan rightsizing berdasarkan hasil beberapa fase, kemudian ubah melalui GitOps dan ukur ulang. Menurunkan requests pod **tidak otomatis menurunkan tagihan VM tetap**; penghematan baru terbukti jika VM/jumlah node atau komponen biaya benar-benar berubah dan target layanan tetap terpenuhi.

Model biaya di bagian D mencakup **satu VM**, bukan satu pod. VM juga membutuhkan resource untuk OS, Kubernetes, dan workload lain. Model bukan perhitungan biaya seluruh laptop/stack capstone. Pajak, egress, backup, operasional manusia, high availability, serta registry, CI, dan observability terpisah masih dikecualikan sesuai file asumsi. CloudStack masih rencana pemetaan deployment; jangan menyebutnya migrasi atau tagihan aktual tanpa bukti.

### F. Urutan Presentasi FinOps dan Evidence

Urutan demo: **resource pod → hasil beban/Grafana → asumsi biaya → output perhitungan → unit cost → keputusan**. Bagian D dapat dijalankan walaupun cluster tidak aktif; bagian A/B/E memerlukan runtime sehat. Generator JPG di bagian C membutuhkan Pillow; perhitungan biaya di bagian D cukup Python standard library.

Penjelasan lisan singkat:

> “Kami cek resource saat diberi beban. Setelah tahu kebutuhan dan batas layanan, kami hitung biaya memakai asumsi satu VM 2 vCPU, RAM 4 GiB, dan storage 20 GiB. Hasil model Rp1.738.000 per bulan. Dengan asumsi 100 ribu request sukses, biaya Rp17.380 per seribu request. Ini simulasi biaya, belum tagihan vendor. Rightsizing harus diuji dulu; mengecilkan requests pod belum otomatis menghemat biaya VM.”

Evidence minimal: versi image/source yang benar-benar diuji, pelaksana, waktu, durasi/beban, hasil sukses/gagal dan resource, requests/limits, file asumsi, output biaya, serta keputusan dan batasnya. Data uji dari laptop/versi lain adalah pembanding historis; jangan ditampilkan sebagai hasil Linux saat ini.

Hasil uji singkat belum menetapkan kapasitas maksimum. Jika load test gagal, tetap simpan hasilnya dan jelaskan rencana perbaikan/pengujian ulang. Biaya ilustratif yang bisa dihitung tidak membuktikan SLO terpenuhi.
