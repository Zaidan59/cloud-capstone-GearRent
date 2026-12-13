# Platform & Delivery GearRent

Dokumen ini merangkum jalur dari perubahan kode sampai aplikasi berjalan di kluster lokal. Konfigurasi sumber ada di repository ini; layanan pendukung dijalankan dengan Docker Compose dan k3d.

## Komponen

| Area | Implementasi | Konfigurasi utama |
| --- | --- | --- |
| Container | Image JVM Quarkus berbasis Eclipse Temurin 21; UID 1001, root filesystem read-only, seccomp default, dan tanpa Linux capabilities tambahan | `app/Dockerfile`, `gitops/base/deployment.yaml` |
| Kubernetes | Kluster k3d, namespace `capstone`, Kustomize, Service, Ingress, health probes dan batas resource | `scripts/create-cluster.*`, `gitops/base/`, `gitops/overlays/dev/` |
| CI | Gitea Actions dengan runner lokal; verifikasi Maven untuk push dan pull request | `app/.gitea/workflows/ci.yml`, `infrastructure/runner/` |
| Registry | OCI Distribution Registry lokal; CI memberi image tag dari 12 karakter SHA Git | `infrastructure/docker-compose.yml`, `infrastructure/k3d/registries.yaml` |
| GitOps CD | CI memperbarui tag di repo GitOps; Argo CD menarik desired state dan melakukan self-heal | `gitops/`, `templates/argocd/application.yaml` |
| Observability | Micrometer Prometheus di aplikasi, Prometheus scrape melalui Ingress, dashboard Grafana terprovisi | `infrastructure/prometheus/`, `infrastructure/grafana/` |

## Alur pengiriman

1. Setiap push dan pull request menjalankan `./mvnw -B verify` pada runner Gitea.
2. Hanya push ke branch `main` yang melanjutkan proses publikasi. Runner membangun image, menjalankan pemindaian Trivy, lalu mendorong image bertag SHA ke registry.
3. CI membuat commit baru pada `overlays/dev/kustomization.yaml` di repository GitOps dengan tag image tersebut.
4. Argo CD mendeteksi commit GitOps dan merekonsiliasi kluster. CI tidak menjalankan `kubectl apply`.
5. Prometheus membaca `/q/metrics` melalui Ingress dan Grafana menyajikan dashboard layanan.

Pemindaian Trivy saat ini merupakan reporting gate (`--exit-code 0`): temuan HIGH/CRITICAL tercatat, tetapi tidak menggagalkan publikasi. Sesuaikan kebijakan ini sebelum memakai pipeline di lingkungan bersama atau produksi.

## Menjalankan lab dan mendorong perubahan

Panduan lengkap setup Windows/Linux, kredensial lab, deploy, dan pemeriksaan layanan tersedia di [README](../README.md) dan [TESTING.md](../TESTING.md). Secara ringkas:

```bash
cp -n infrastructure/.env.example infrastructure/.env
./scripts/up-core.sh
./scripts/bootstrap-gitea.sh
./scripts/start-runner.sh
./scripts/create-cluster.sh
./scripts/bootstrap-project.sh
./scripts/install-argocd.sh
./scripts/deploy-lab.sh
./scripts/up-observability.sh
```

Commit aplikasi ke repository kerja biasa, lalu gunakan `scripts/deploy-lab.sh` untuk mendorong subtree `app/` ke Gitea lokal. Perubahan manifest pada `gitops/` didorong terpisah menggunakan `scripts/sync-gitops.sh`. Jangan commit `infrastructure/.env`, token runner, atau secret runtime.

Verifikasi alur dengan melihat status workflow di Gitea, commit tag image di repo `capstone-gitops`, status `Synced`/`Healthy` di Argo CD, pod siap di namespace `capstone`, target Prometheus `UP`, dan dashboard GearRent di Grafana.
