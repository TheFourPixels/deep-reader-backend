# Развёртывание и эксплуатация

## Локальный запуск

Скопируйте [пример конфигурации](../../.env.example) в .env. Выполните `docker compose up --build -d`. Приложение и PostgreSQL запускаются в Compose. Для запуска Java вне Docker используйте JDK 25 и `./mvnw spring-boot:run` или `.\mvnw.cmd spring-boot:run` с доступной PostgreSQL. Проверьте `GET /api/v1/health`.

По умолчанию используются mock-адаптеры. Python-режим требует адреса и версии развёрнутой модели. Java вызывает внутренний маршрут из [черновика](../specs/04_python_ai_contract.yaml). Текущий Python его ещё не предоставляет. DeepL выбирается независимо.

| Переменная | Назначение | По умолчанию | Обязательность |
|---|---|---|---|
| PORT | Порт HTTP | 8080 | Нет |
| SPRING_DATASOURCE_URL | JDBC URL | — | Все режимы Java |
| SPRING_DATASOURCE_USERNAME | Пользователь PostgreSQL | — | Все режимы Java |
| SPRING_DATASOURCE_PASSWORD | Пароль пользователя PostgreSQL | — | Все режимы Java |
| DB_POOL_MAX / DB_POOL_MIN | Пул JDBC | 10 / 2 | Нет |
| AI_LLM_PROVIDER | mock или python | mock | Нет |
| AI_TRANSLATOR_PROVIDER | mock или deepl | mock | Нет |
| APP_AI_PYTHON_BASE_URL | HTTP(S) origin без пути | — | python |
| AI_PYTHON_MODEL_VERSION | Версия развёртывания модели и chat template | — | python |
| AI_PYTHON_DEADLINE | Общий дедлайн Python, включая connect, отправку, заголовки и полное тело | 12s (max 12s) | Нет, python |
| AI_PYTHON_CONNECT_TIMEOUT | Максимум на подключение внутри общего дедлайна | 2s (max 2s) | Нет, python |
| AI_MAX_CONTEXT_TOKENS | Верхняя граница оценки полного входа | 4096 | Нет |
| AI_MODEL_CONTEXT_WINDOW | Настроенное окно модели | 8192 | Нет |
| AI_MAX_OUTPUT_TOKENS | Максимальная генерация и резерв окна | 500 | Нет |
| AI_TEMPERATURE | Параметр выборки модели | 0.2 | Нет |
| AI_PROMPT_VERSION | Версия каталога ресурсов | v2 | Нет |
| DEEPL_API_KEY | Ключ перевода | — | deepl |
| DEEPL_DEADLINE | Общий дедлайн DeepL, включая connect, отправку, заголовки и полное тело | 3s (max 3s) | Нет, deepl |
| EXPLAIN_CACHE_TTL_DAYS / TRANSLATE_CACHE_TTL_DAYS | TTL L2 | 30 / 90 | Нет |
| CACHE_L1_MAX_SIZE / CACHE_L1_TTL_HOURS | Размер и TTL L1 | 10000 / 1 | Нет |
| LOG_LEVEL | Уровень логов приложения | INFO | Нет |
| DB_NAME / DB_USERNAME / DB_PASSWORD | Инициализация PostgreSQL в Compose | — | Compose |
| DB_PORT / DB_INTERNAL_PORT | Публикуемый и внутренний порт БД в Compose | см. .env.example | Compose |

Нормативные дедлайны и Circuit Breaker сведены в [ARCH-06](../specs/01_architecture.md#отказоустойчивость). Python и DeepL выполняются одной попыткой без автоматического Retry. Java отменяет исходящий HTTP по возможности при истечении дедлайна; это не гарантирует остановку уже начавшегося Python inference. Redirect запрещён, дедлайн охватывает чтение полного тела ответа. Метрики провайдерного транспорта/envelope отделены от бизнес-результата explain; explain success/error фиксируется отдельно. DeepL success регистрируется только после полной валидации перевода. Метрики токенов записываются только при наличии usage. Настроенная версия Python остаётся тегом и при ошибке; фактическое имя модели отмечается только при полученном ответе, а произвольное HTTP model не становится тегом.

Для чистых проверок используйте `./mvnw clean test` и `./mvnw clean verify`. Суффикс IT не входит в обычный запуск Surefire. Запустите `./mvnw -Dtest=PostgresCacheAdapterIT test` с Docker. Пропуск при отсутствии демона не подтверждает PostgreSQL. Разбор охватывают HTTP stub и MVC-тесты.

## 2. Развертывание в Kubernetes (Kustomize)

Вся инфраструктура развёртывания описана декларативными манифестами в директории `k8s/` и управляется с помощью **Kustomize**.

### 2.1. Пошаговый деплой в Minikube / K8s

1. **Подготовка окружения (Minikube):**
   ```bash
   minikube start --driver=docker --cpus=4 --memory=8192
   
   # Направляем локальный Docker CLI на демон Minikube:
   # PowerShell:
   minikube docker-env | Invoke-Expression
   # Linux / macOS / Bash:
   eval $(minikube docker-env)
   ```

2. **Сборка production Docker-образа:**
   ```bash
   docker build -t deep-reader-app:latest .
   ```

3. **Применение манифестов Kustomize:**
   ```bash
   kubectl apply -k k8s/
   ```

4. **Проверка статуса подов:**
   ```bash
   kubectl get pods -n deep-reader
   kubectl get pods -n monitoring
   ```

### 2.2. Проброс портов к сервисам (Port-Forwarding Cheat Sheet)

```bash
# 1. REST API бэкенда:
kubectl port-forward -n deep-reader service/deep-reader-app 8080:8080

# 2. VictoriaMetrics (PromQL / TSDB):
kubectl port-forward -n deep-reader service/victoria-metrics 8428:8428

# 3. VictoriaLogs UI (веб-интерфейс поиска логов):
kubectl port-forward -n deep-reader service/victoria-logs 9428:9428

# 4. Alertmanager (управление алертами и оповещениями):
kubectl port-forward -n deep-reader service/alertmanager 9093:9093

# 5. Grafana (дашборды метрик, JVM и SLA):
kubectl port-forward -n deep-reader service/grafana 3000:3000
```

---

## 3. Наблюдаемость (Observability)

### 3.1. Структурированные JSON-логи (Logback Custom Layout)
Все логи приложения выводятся в `STDOUT` в формате однострочного JSON (`CustomJsonLayout`).
Запись в контексте HTTP-запроса содержит сквозной `trace_id` из MDC, проставляемый в [`TraceContextFilter`](../../src/main/java/com/teamfourpixels/deepreaderbackend/config/TraceContextFilter.java):

```json
{
  "timestamp": "2026-11-13T12:00:15.123Z",
  "level": "WARN",
  "service": "deep-reader-backend",
  "trace_id": "c1f7b7e2-4c28-4e89-8d7d-2be68e64b633",
  "span_id": "8f3b2a1c0e4d0000",
  "thread": "http-nio-8080-exec-1",
  "message": "Python generation failed: request_id=550e8400-e29b-41d4-a716-446655440000, status=503",
  "context": {
    "http_method": "POST"
  }
}
```
Логи собираются через **Vector DaemonSet** и направляются в **VictoriaLogs**. Поиск по запросу пользователя выполняется по фильтру `trace_id: "..."`.

---

### 3.2. SRE Метрики Micrometer & Prometheus

Метрики отдаются через стандартный эндпоинт **`/actuator/prometheus`**.

| Имя метрики | Тип | Теги | Назначение |
| :--- | :--- | :--- | :--- |
| `ai.llm.duration.seconds` | Timer / Histogram | `provider`, `model`, `status` | Задержка вызовов Python AI (p50, p95, p99). |
| `ai.provider.latency.seconds` | Timer / Histogram | `provider`, `status` | Задержка внешних вызовов Python и DeepL. |
| `ai.translation.duration.seconds` | Timer / Histogram | `provider`, `status` | Задержка внешнего вызова DeepL API. |
| `ai.tokens.consumed.total` | Counter | `model`, `token_type` (`prompt`, `completion`) | Суммарное потребление токенов для учёта расходов. |
| `ai.cache.requests.total` | Counter | `action`, `level` (`L1`, `L2`), `result` (`hit`, `miss`) | Эффективность двухуровневого кэша. |
| `ai.errors.total` | Counter | `error_code`, `provider` | Счётчик ошибок по классам и источникам. |
| `ai.requests.total` | Counter | `endpoint` | Вызовы сценариев explain и translate после проверки HTTP-запроса. |
| `http.server.requests` | Timer / SLA | `uri`, `status`, `method` | RED-метрики HTTP-слоя (Rate, Errors, Duration). |

---

### 3.3. Дашборды Grafana (`k8s/monitoring/`)

В директории `k8s/monitoring/` расположены готовые JSON-модели дашбордов для импорта в Grafana:
- [**`k8s/monitoring/grafana-dashboard.json`**](../../k8s/monitoring/grafana-dashboard.json) — основной дашборд сервиса:
  - **SLA & Availability:** доступность API (порог 99%), задержки p50/p95/p99.
  - **Application Performance:** RED-метрики (RPS, статус-коды HTTP, распределение по эндпоинтам).
  - **Runtime and System Resources:** использование кучи JVM Heap, сборка мусора GC, исчерпание пула соединений HikariCP.
  - **AI Proxy & Cache Performance:** попадания/промахи кэша L1 vs L2 (`ai_cache_requests_total`), задержки LLM p95 (`ai_llm_duration_seconds_bucket`), скорость расхода токенов (`ai_tokens_consumed_total`) и график ошибок по классам (`ai_errors_total`).
- [**`k8s/monitoring/postgres-dashboard.json`**](../../k8s/monitoring/postgres-dashboard.json) — мониторинг экземпляра PostgreSQL (транзакции, блокировки, размер UNLOGGED таблицы кэша).

---

## 4. SRE Ранбук по алертам (`k8s/14-alerting-rules.yaml`)

Правила мониторинга непрерывно вычисляются демоном **vmalert**. Ниже приведены инструкции по реагированию для дежурного инженера.

### 4.1. `AiLlmHighLatency` (Warning)
- **Условие:** `histogram_quantile(0.95, sum(rate(ai_llm_duration_seconds_bucket[2m])) by (le)) > 8` в течение 2 минут.
- **Симптом:** p95 времени ответа внешнего AI-сервиса превышает 8 секунд. Пользователи видят долгий индикатор загрузки.
- **Действия инженера:**
  1. Откройте дашборд Grafana и проверьте график `ai.llm.duration.seconds` в разрезе статусов.
  2. Проверьте доступность Python AI сервиса по `APP_AI_PYTHON_BASE_URL`.
  3. Проверьте процент кэш-хитов `ai.cache.requests.total`. Если процент хитов упал, убедитесь в доступности L2-кэша (`/api/v1/health`).
  4. Сверьте настроенный таймаут чтения с фактическим временем inference.

---

### 4.2. `AiHighEmptyResponseRate` (Critical)
- **Условие:** Доля ошибок `EMPTY_AI_RESPONSE` превышает 2% от общего числа запросов `/api/v1/explain` за 5 минут.
- **Симптом:** Пользователи получают HTTP 422 Unprocessable Content. Java получила непригодный результат генерации.
- **Действия инженера:**
  1. Сопоставьте рост метрики `ai.errors.total` с публичными ошибками по `trace_id`.
  2. Проверьте логи напарника на стороне Python-сервиса на наличие ошибок валидации входного текста.
  3. Убедитесь, что модель в Python-сервисе возвращает полный [структурированный результат](../specs/04_python_ai_contract.yaml) и `finish_reason: stop`.

---

### 4.3. `AiExternalProvider5xx` (Critical)
- **Условие:** Доля сбоев внешних провайдеров (`ai_provider_latency_seconds_count{status="error"}`) превышает 5% за 1 минуту.
- **Симптом:** Рост числа ответов 502 Bad Gateway (`LLM_PROVIDER_ERROR` или `TRANSLATION_FAILED`). Срабатывание Circuit Breaker.
- **Действия инженера:**
  1. Проверьте состояние Circuit Breaker в логах (`"Circuit breaker open: python-ai-service"` или `"deepl"`).
  2. Проверьте доступность настроенного сервиса Python и состояние DeepL API.
  3. Проверьте переменные окружения и наличие ключей в Secret Kubernetes (`kubectl describe secret deep-reader-secret -n deep-reader`).
  4. Сверьте частоту отказов с состоянием Circuit Breaker.

---

### 4.4. `HikariCPConnectionPoolExhaustion` (Critical)
- **Условие:** Активные соединения пула HikariCP превышают 80% от максимума в течение 10 секунд.
- **Симптом:** Потоки Tomcat блокируются в ожидании соединения с PostgreSQL при записи или чтении L2-кэша.
- **Действия инженера:**
  1. Проверьте активность долгих транзакций в PostgreSQL:
     ```sql
     SELECT pid, now() - query_start AS duration, query FROM pg_stat_activity WHERE state != 'idle';
     ```
  2. Убедитесь, что индекс `idx_ai_cache_expires` не повреждён и фоновая очистка `DELETE FROM ai_cache_entries` не блокирует таблицу.
  3. Увеличьте `DB_POOL_MAX` (по умолчанию 10) в настройках Deployment приложения.
