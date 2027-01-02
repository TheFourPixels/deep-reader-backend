# Интеграция Python AI Service

[Формальный контракт](../specs/04_python_ai_contract.yaml) имеет статус DRAFT. Текущий Python-сервис пока не реализует маршрут. Java отвечает за формирование сообщений и валидацию explain. Python сохраняет роли, порядок и содержание сообщений, применяет chat template, проверяет фактический бюджет и выполняет inference.

`POST /internal/v1/generate` · `Content-Type: application/json` · UTF-8. Контракт остаётся DRAFT, маршрут ожидает реализации Python-командой.

```json
{
  "request_id": "550e8400-e29b-41d4-a716-446655440000",
  "messages": [
    {"role": "system", "content": "Explain the phrase in context. Return the expected JSON."},
    {"role": "user", "content": "{\"selected_text\":\"a piece of cake\",\"current_sentence\":\"The exam was a piece of cake.\",\"target_language\":\"ru\"}"}
  ],
  "temperature": 0.2,
  "max_tokens": 500,
  "response_format": "json"
}
```

```json
{
  "request_id": "550e8400-e29b-41d4-a716-446655440000",
  "content": "{\"contextual_meaning\":\"Очень простое дело\",\"phenomenon_type\":\"idiom\",\"explanation\":\"Говорящий считает экзамен лёгким.\",\"stylistic_coloring\":\"informal\",\"spoiler_alert\":false}",
  "model": "example-model",
  "usage": {"prompt_tokens": 120, "completion_tokens": 80, "total_tokens": 200},
  "finish_reason": "stop"
}
```

Пример HTTP 503.

```json
{"request_id":"550e8400-e29b-41d4-a716-446655440000","code":"MODEL_UNAVAILABLE","message":"Inference service unavailable"}
```

Реализуйте отдельный маршрут и проверку обязательных полей по OpenAPI. Сохраняйте ровно два переданных сообщения, их порядок, роли и содержимое; маршрут не должен подменять их собственным промптом или обращаться к legacy `/v1/ai/analyze`. Python применяет совместимый с выбранной моделью chat template, считает фактические токены реальным tokenizer после его применения и резервирует `max_tokens`. Возвращайте тот же UUID, фактический finish_reason и usage только при наличии статистики. Для переполнения окна используйте 422. Исключите промпты, ответы и секреты из логов. Операция использует только переданные messages.

Java задаёт общий дедлайн до 12s, включая подключение, отправку, заголовки и полное чтение body; connect cap до 2s входит в него. Java делает одну попытку, запрещает redirect и по timeout отменяет HTTP-обмен по возможности. Это не означает, что уже запущенный inference остановлен: Python не должен заявлять такую гарантию без отдельного механизма и подтверждения. Совместимость требует проверки фактического chat template, tokenizer/model версии, размеров и envelope по DRAFT контракту.

После реализации маршрута настройте [режим python](../operations/DEPLOYMENT_AND_RUNBOOK.md) и выполните интеграционные проверки UTF-8, корреляции, ошибок, совместимости ответа, обрезанной генерации, общего 12s дедлайна и cache hit. Измеряйте время генерации с реальными tokenizer и chat template. Все реплики Python должны использовать одну согласованную версию модели и шаблона; проверяйте это при rollout, чтобы результат не зависел от выбранной реплики. Java выполняет одну попытку без автоматического Retry. Объединение конкурентных одинаковых запросов — отдельное улучшение DR-03.
