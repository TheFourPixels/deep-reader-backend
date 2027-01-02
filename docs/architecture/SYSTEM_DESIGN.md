# Системный дизайн

[Спецификация архитектуры](../specs/01_architecture.md) · [Правила explain](../specs/03_ai_logic.md)

```mermaid
flowchart LR
    Android -->|Публичный API| Java
    Java -->|Внутренний API| Python
    Python --> LLM
    Java --> DeepL
    Java --> Caffeine
    Java --> PostgreSQL
```

```mermaid
flowchart LR
    InAdapter["adapter.in · HTTP и DTO"] --> InPort["port.in · сценарий"]
    InPort --> Domain["domain · правила и модели"]
    App["application · координация и промпты"] --> InPort
    App --> Domain
    App --> OutPort["port.out · генерация, перевод, кэш и метрики"]
    OutAdapter["adapter.out · HTTP и хранение"] --> OutPort
    Config["infrastructure · конфигурация и wiring"] --> App
    Config --> OutAdapter
```

Стрелки показывают зависимости исходного кода, а не вызовы во время исполнения. `ExplainSettings` принадлежит application; инфраструктурная конфигурация преобразует свойства в эту неизменяемую модель. Технические события идут через порт `AiMetrics`, который реализует инфраструктурный адаптер. Domain не зависит от инфраструктуры.

## Попадание в кэш

```mermaid
sequenceDiagram
    Android->>Java: POST explain
    Java->>Java: Проверка и ключ
    Java->>Cache: Поиск в L1 и L2
    Cache-->>Java: Проверенные поля
    Java-->>Android: 200 cached=true
```

## Генерация

```mermaid
sequenceDiagram
    Android->>Java: POST explain
    Java->>Cache: Поиск по ключу
    Cache-->>Java: Промах
    Java->>Python: POST /internal/v1/generate
    Python->>LLM: Inference
    LLM-->>Python: Генерация
    Python-->>Java: Результат
    Java->>Java: Проверка транспорта и бизнес-полей
    Note over Java: общий дедлайн 12s включает полное тело ответа
    Java->>Cache: Сохранение проверенных полей
    Java-->>Android: 200 cached=false
```

## Невалидный результат

```mermaid
sequenceDiagram
    Android->>Java: POST explain
    Java->>Python: Генерация после промаха
    Python-->>Java: Невалидный результат
    Java->>Java: Регистрация безопасной ошибки
    Java-->>Android: 422 EMPTY_AI_RESPONSE
```

Java проверяется через локальный HTTP stub. Реальный маршрут ожидает реализации в Python.

Для DeepL общий бюджет translate — 3s. Python и DeepL выполняются одной попыткой без автоматического Retry; connect cap 2s входит в общий бюджет, отдельного read timeout нет. По дедлайну Java отменяет HTTP-обмен по возможности, но это не подтверждает остановку уже запущенного Python inference. Детали Circuit Breaker и классификации ошибок заданы в [ARCH-06](../specs/01_architecture.md#отказоустойчивость).
