# Meshtastic protobufs (справочная копия, не компилируется)

Источник: https://github.com/meshtastic/protobufs, тег **v2.7.26** (прошивки линейки 2.7.x), коммит `da60cee`.
Скопировано транзитивное замыкание `mesh.proto` и `portnums.proto` (9 файлов). Лицензия исходных `.proto` — **GPL-3.0** (файл `LICENSE` рядом).

## Зачем они в репозитории и почему не в `app/src/main/proto`

- Файлы лежат вне `src/main`, поэтому Gradle-плагин protobuf их **не генерирует** и в сборку/APK они не попадают.
- Клиент `MeshtasticClient` (`:network`, пакет `mesh`) использует крошечный ручной кодек protobuf только для нужных полей
  (`ToRadio`, `FromRadio`, `MeshPacket`, `Data`, `MyNodeInfo`, `NodeInfo`, `User`, `QueueStatus`). Номера полей взяты из этих файлов.
- Корректность кодека проверяется тестами на векторах, которые порождает **официальный protoc** из этих же `.proto`:
  `tools/meshtastic/gen_test_vectors.py` → `network/src/test/java/com/ramka/network/mesh/MeshtasticVectors.kt`.

## Лицензия

Проектные `.proto` Meshtastic распространяются под GPL-3.0. Решение, оставлять ли их копию в репозитории Privet,
зависит от выбранной лицензии проекта; код кодека написан независимо и использует только номера полей протокола.

## Обновление версии

1. Заменить файлы из нужного тега, обновить этот README.
2. `python tools/meshtastic/gen_test_vectors.py` (нужны `grpcio-tools` и `protobuf`).
3. Прогнать тесты `:network`.
