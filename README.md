# Система баг-репортов для [!mrak](https://store.steampowered.com/app/3794260/mrak_Demo)

Сервис приёма баг-репортов. Отчёты отправляются на почту, скриншоты и логи прикладываются к письму.

## Возможности

* `POST /report-send` — баг-репорт: `title`, `text`, `imageFile` и опциональный `logFile`.
  Требует `Authorization: Bearer` с токеном из `/telemetry/auth/steam`; без него — `401`,
  при превышении лимита на аккаунт (по умолчанию 40 отчётов в час) — `429`. Анонимный приём
  можно временно вернуть через `REPORT_REQUIRE_AUTH=false` (по умолчанию `true`).
* `POST /telemetry/auth/steam` — обмен Steam-билета на Bearer-токен: проверка билета
  (`AuthenticateUserTicket`) и лицензии Playtest (`CheckAppOwnership`) через Steam Web API.
  Токен живёт 1 час, в БД хранится только его SHA-256 хеш.
* `POST /telemetry/batches` — приём пачки событий с Bearer-токеном, дедупликация по `event_id`,
  к событиям добавляется `player_id` аккаунта.
* `POST /crash-ingest/api/<project>/minidump/` — приём Crashpad-минидампов Sentry (multipart,
  в том числе chunked): дедупликация по `guid`, дамп/лог/метаданные уходят вложением в письмо.
* `POST /crash-ingest/api/<project>/envelope/` — приём сырого Sentry Envelope, тело сохраняется
  письмом (запись о краше не создаётся).
* Ограничение частоты запросов (Bucket4j): 3 запроса в минуту с одного IP, при превышении — `429`.
* `GET /get-frontend-report` — всегда возвращает `false` (feature-toggle удалён).
* `GET /healthcheck` — проверка живости сервиса.

## Локальный запуск

Для полного запуска нужны Docker с Compose и соседний каталог `mrak-main-page`: `docker-compose.yml`
собирает веб-интерфейс из `../mrak-main-page`.

1. Склонируйте этот репозиторий и [`mrak-main-page`](https://github.com/FireG45/mrak-main-page) в одну папку.
2. В корне этого репозитория скопируйте `.env.example` в `.env` и заполните `EMAIL_USERNAME`,
   `EMAIL_PASSWORD` (SMTP Яндекса) и `STEAM_PUBLISHER_KEY` (Publisher Web API Key
   с доступом к AppID плейтеста; хранится только на сервере). Без ключа обмен билетов отвечает `503`.
   Для отчётов без Steam-токена (локальная отладка формы) выставьте `REPORT_REQUIRE_AUTH=false`,
   лимит на аккаунт задаётся `REPORT_ACCOUNT_RATE_LIMIT_PER_HOUR`.
3. Запустите `docker compose up --build` из корня репозитория.

Report-service доступен на `http://localhost:8080`, фронтенд — на `http://localhost:3000`.

Для локальной разработки профиль `local` разрешает CORS с `http://localhost:3000`
(`SPRING_PROFILES_ACTIVE=local`); в проде origin задаётся через `CORS_ALLOWED_ORIGINS`.

## Приём краш-репортов (Sentry Crashpad)

Windows-сборки !mrak отправляют нативные краши через Sentry Godot SDK (Crashpad) на DSN:

```
https://460b1cecf4f2d4bb4eeac641aff7e871@mrak-bre.ru/crash-ingest/1
```

Публичный ключ DSN задаётся `CRASH_INGEST_PUBLIC_KEY` (совпадает с `.env.example`), номер
проекта — `CRASH_INGEST_PROJECT_ID` (по умолчанию `1`). Ключ публичен, потому что зашит в
клиентскую сборку; защита — проверка проекта и ключа, лимиты частоты и размеров. Steam-токен
не требуется: запросы шлёт отдельный процесс Crashpad. Без настроенного ключа маршрут отвечает
`503`.

* `POST /crash-ingest/api/1/minidump/` — обязательная часть `upload_file_minidump` (≤20 MiB).
  Прочие файловые части (например, `godot.log`) уходят вложениями письма; `build_id` и
  `session_id` берутся из плоских полей, JSON-поля `sentry`, `sentry[tags][...]` или из
  msgpack-вложения `__sentry-event` (`tags` внутри события).
  `guid` — идентификатор клиента Crashpad. Дедупликация — по `(project_id, SHA-256 минидампа)`:
  повторная отправка того же `.dmp` отвечает `2xx`, второй записи и второго письма нет,
  а разные падения одного клиента дают отдельные записи и письма.
  Суммарный размер вложений ≤30 MiB. Тело может приходить `Transfer-Encoding: chunked`
  и/или с `Content-Encoding: gzip` (Crashpad): распакованное тело ограничено 32 MiB
  (`CRASH_INGEST_MAX_DECOMPRESSED_BYTES`), при превышении — `413`.
* `POST /crash-ingest/api/1/envelope/` — тело Envelope (≤10 MiB) сохраняется как есть
  вложением письма; счётчик крашей не увеличивается. Служебные session-конверты
  (`{"type":"session"}`) принимаются, но письмом не отправляются.

Файлы не хранятся на сервере: дамп, лог и `crash-metadata.json` приходят письмом на
`EMAIL_USERNAME`. В `crash_reports` остаются `report_id`, `project_id`, `crashpad_guid`
(ID клиента), `dump_sha256`, `received_at`, `build_id`, `session_id`, тема письма, размеры
и sha256 вложений. Письмо ищется в ящике по `report=<report_id>` или `session=<session_id>`.

Найти отчёт и события того же запуска:

```sql
SELECT report_id, received_at, build_id, session_id, email_subject, email_sent_at
FROM crash_reports
WHERE session_id = '<session_id>';

SELECT event_seq, occurred_at, name, level_id, mission_id, properties
FROM telemetry_events
WHERE session_id = CAST('<session_id>' AS uuid)
ORDER BY event_seq;
```

Если письмо не ушло, запись остаётся с `email_sent_at IS NULL`, сервер отвечает `5xx`,
а повторная доставка с тем же `guid` досылает письмо без второй записи. Срок хранения
дампов задаётся политикой почтового ящика.

Для прода добавить `CRASH_INGEST_PROJECT_ID` и `CRASH_INGEST_PUBLIC_KEY` в `.env` и
обновить nginx: `cp nginx.conf /etc/nginx/sites-enabled/mrak-bre.ru && nginx -t && systemctl reload nginx`.

## Мониторинг

`monitoring/healthcheck.sh` — долгоживущий процесс на хосте: проверяет readiness,
ключевые URL, состояние контейнеров, диск, свежесть бэкапа БД и всплески 5xx/429/401
в access-логе nginx, шлёт алерты в Telegram (`TELEGRAM_BOT_TOKEN`, `TELEGRAM_CHAT_ID`
из `.env`; `TELEGRAM_API_IP` — опциональный резолв api.telegram.org мимо DNS).
Запуск через `monitoring/bug-report-monitor.service`.

`monitoring/fail2ban/mrak-report-limit.*` — jail, который банит IP за повторные
срабатывания `limit_req` nginx только в зоне `report` (`/api/report-send`), не задевая
телеметрию игроков за общим NAT.

## Архитектура

Godot-клиент → `report-service` → SMTP-письмо с вложениями. Браузерная форма багрепорта
оставлена для совместимости, но отключена (`/get-frontend-report` всегда `false`).
Краши Crashpad идут тем же путём: файлы сохраняются вложением письма, в БД — только метаданные.

### Report Service

Spring Boot приложение:

* принимает баг-репорты и краш-репорты Sentry Crashpad;
* отправляет письмо через `smtp.yandex.ru` (JavaMail), прикладывая скриншот, лог,
  минидамп и метаданные;
* принимает телеметрию Playtest в PostgreSQL: обменивает Steam-билет на токен,
  проверяет лицензию аккаунта и пишет события с внутренним `player_id`;
* хранит метаданные крашей в PostgreSQL с дедупликацией по Crashpad `guid`;
* ограничивает частоту запросов и отдаёт healthcheck.

## Технологии

* **Backend**: Spring Boot (Java 17), Spring Mail
* **Rate limiting**: Bucket4j + Caffeine
* **Контейнеризация**: Docker Compose
