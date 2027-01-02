# 🗄 Архитектура базы данных и двухуровневого кэша

В данном документе описывается концепция хранения данных, схема таблицы кэша, выбор технологий и алгоритмы инвалидации сервиса **Deep Reader Backend**.

---

## 1. Данные в кэше

Java не хранит EPUB, позицию чтения и полный контекст как самостоятельные сущности. Таблица содержит хэш запроса, срок жизни и результат. Поля объяснения и перевода могут содержать цитаты. Новые записи explain содержат contextualMeaning, phenomenonType, explanation и stylisticColoring. Исходный selected_text восстанавливается из текущего запроса, cached и processing_time_ms вычисляются заново. Translate хранит только проверенный результат в строгом JSON-формате `translated_text` и необязательного `source_language`.

Старые записи могут содержать сериализованный selectedText. Новая версия ключа их не читает, они остаются до истечения TTL и фоновой очистки. [Формула ключа](../specs/03_ai_logic.md).

## 2. Схема базы данных (таблица `ai_cache_entries`)

Все данные L2-кэша хранятся в оптимизированной таблице `ai_cache_entries`.

### 2.1. ER-диаграмма (Mermaid)

```mermaid
erDiagram
    AI_CACHE_ENTRIES {
        VARCHAR(64) hash_key PK "Криптографический SHA-256 хэш (hex)"
        VARCHAR(16) cache_type "Тип записи: EXPLAIN или TRANSLATE"
        TEXT response_data "Сериализованный JSON-ответ"
        TIMESTAMPTZ created_at "Время сохранения записи"
        TIMESTAMPTZ expires_at "Время истечения срока актуальности (TTL)"
    }
```

### 2.2. Спецификация колонок

| Колонка | Тип данных | Nullable | Описание |
| :--- | :--- | :---: | :--- |
| `hash_key` | `VARCHAR(64)` | **НЕТ** | **PRIMARY KEY**. 64-символьная hex-строка SHA-256 хэша канонизированного запроса. |
| `cache_type` | `VARCHAR(16)` | **НЕТ** | Тип кэшируемой операции (`EXPLAIN` или `TRANSLATE`). |
| `response_data` | `TEXT` | **НЕТ** | Поля проверенного объяснения или `TranslationCacheEntry`. |
| `created_at` | `TIMESTAMPTZ` | **НЕТ** | Временная метка создания записи (по умолчанию `CURRENT_TIMESTAMP`). |
| `expires_at` | `TIMESTAMPTZ` | **НЕТ** | Момент времени, после которого запись считается недействительной. |

### 2.3. Индексы таблицы

1. **`PRIMARY KEY (hash_key)`**: B-tree индекс для поиска по ключу.
2. **`idx_ai_cache_expires_at (expires_at)`**: Отдельный B-tree индекс для быстрого поиска и фонового удаления просроченных записей планировщиком без полного сканирования таблицы (`Seq Scan`).

---

## 3. Выбор PostgreSQL `UNLOGGED` vs Redis

В классических архитектурах в качестве распределённого кэша часто выбирают Redis. В Deep Reader Backend было принято архитектурное решение использовать **UNLOGGED таблицу в PostgreSQL** в сочетании с **L1 Caffeine в памяти JVM**.

### Преимущества UNLOGGED PostgreSQL:
1. **Отсутствие накладных расходов на WAL (Write-Ahead Logging):**
   UNLOGGED таблицы в PostgreSQL не пишут изменения в журнал предзаписи (WAL). Это увеличивает скорость операций записи (`INSERT`/`UPDATE`) в 3–5 раз, приближая производительность к In-Memory NoSQL базам данных.
2. **Консолидация инфраструктурного стека:**
   Нет необходимости развёртывать, кластеризовать, резервировать и мониторить дополнительный кластер Redis. Достаточно единого надёжного экземпляра PostgreSQL.
3. **Безопасность при аварийном завершении:**
   При сбое питания PostgreSQL автоматически очищает UNLOGGED таблицы при старте. Так как это кэш, потеря данных не является критичной — данные прозрачно восстановятся из вызовов внешних API по мере поступления запросов.
4. **Стандартный SQL и лёгкие миграции:**
   Поддержка транзакций, стандартных миграций через Liquibase и стандартных пулов соединений (HikariCP).

---

## 4. Двухуровневая стратегия кэширования (L1 + L2)

```mermaid
flowchart TD
    Req["Входящий запрос"] --> Gen["Генерация SHA-256 ключа"]
    Gen --> L1Check{"Проверка L1 (Caffeine In-Memory)"}
    L1Check -- "HIT" --> RetL1["Возврат клиенту (cached: true)"]
    L1Check -- "MISS" --> L2Check{"Проверка L2 (PostgreSQL UNLOGGED)"}
    L2Check -- "HIT" --> Promo["Промоушн записи в L1 Caffeine"]
    Promo --> RetL2["Возврат клиенту (cached: true)"]
    L2Check -- "MISS" --> ExtCall["Вызов внешнего провайдера (Python AI Service / DeepL)"]
    ExtCall --> Save["Сохранение в L1 и L2 с TTL"]
    Save --> RetNew["Возврат клиенту (cached: false)"]
```

- **L1 In-Memory (Caffeine):**
  - Расположен непосредственно в хипе JVM приложения.
  - Лимит: `app.cache.l1-max-size: 10000` записей (политика вытеснения Window TinyLFU).
  - Максимальный срок жизни: `app.cache.l1-ttl-hours: 1` час. При записи или продвижении из L2 эффективный TTL равен `min(configuredL1TTL, expires_at − now)`; HIT не продлевает абсолютный срок.
- **L2 Персистентный кэш (PostgreSQL UNLOGGED):**
  - Общий кэш между всеми репликами сервиса в кластере Kubernetes.
  - Срок жизни (TTL):
    - `EXPLAIN`: **30 дней**.
    - `TRANSLATE`: **90 дней**.

---

## 5. Ключи кэша

Для explain используются [структурированные компоненты ключа](../specs/03_ai_logic.md). Фактические тексты сообщений хэшируются с сохранением пунктуации и границ полей.

Translate использует provider-isolated ключ `SHA-256(JSON(["translate-v2", "translate", translatorProvider, normalizedText, normalizedSourceOrNull, normalizedTarget]))`. JSON-компоненты сериализуются однозначно, поэтому разделители пользовательского текста не создают коллизии формата. Провайдер — `mock` или `deepl`; ключи и адреса не включаются. Текст нормализуется по правилам [AI-спецификации](../specs/03_ai_logic.md#кэширование), а отсутствующий язык источника кодируется JSON `null`, отдельно от явного `"auto"`. Старые ключи перестают читаться новой версией и естественно истекают по TTL без массовой очистки.

Значение translate-v2 — один JSON-объект. `translated_text` обязателен и должен быть непустой непробельной строкой; `source_language` необязателен и может быть null, а заданная строка также должна быть непустой. Повреждённая запись удаляется только по текущему ключу и обрабатывается как cache miss; сырая строка не возвращается как перевод. Ошибка инфраструктуры кэша не маскируется как ошибка JSON.

`expires_at` — абсолютная граница хранения в L2. При начальной записи и продвижении L2 → L1 применяется `effectiveTTL = min(configuredL1TTL, expires_at − now)`. Остаток `<= 0` означает miss. Обращение к записи не обновляет `expires_at`; срок меняется только при замене результата.

## 6. Защита от протухания и фоновая очистка

1. **Защита на уровне чтения (Stale-Read Prevention):**
   Запрос на чтение всегда содержит предикат `expires_at > NOW()`:
   ```sql
   SELECT response_data FROM ai_cache_entries WHERE hash_key = ? AND expires_at > NOW()
   ```
   Просроченная строка не читается из L2. У уже загруженных в L1 значений действует собственный TTL.

2. **Фоновый сборщик мусора (Scheduled Garbage Collection):**
   В классе `PostgresCacheAdapter` настроена периодическая фоновая задача:
   ```java
   @Scheduled(cron = "0 0 * * * *")
   public void cleanupExpired() {
       jdbc.update("DELETE FROM ai_cache_entries WHERE expires_at < NOW()");
   }
   ```
   Каждый час удаляются все устаревшие строки. Поиск просроченных строк использует индекс `idx_ai_cache_expires_at`.

---

## 7. Управление схемой через Liquibase

Схема базы данных находится под полным версионным контролем через **Liquibase**.
- Главный манифест: [`src/main/resources/db/changelog/db.changelog-master.yaml`](../../src/main/resources/db/changelog/db.changelog-master.yaml)
- Миграция создания кэша: [`src/main/resources/db/changelog/changes/V1__create_ai_cache.sql`](../../src/main/resources/db/changelog/changes/V1__create_ai_cache.sql)

```sql
CREATE UNLOGGED TABLE ai_cache_entries (
    hash_key VARCHAR(64) PRIMARY KEY,
    cache_type VARCHAR(16) NOT NULL,
    response_data TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_ai_cache_expires_at ON ai_cache_entries (expires_at);
```
Миграции применяются автоматически при старте приложения (`spring.liquibase.enabled: true`).
