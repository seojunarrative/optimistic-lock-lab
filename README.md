# optimistic-lock-lab

두 요청이 같은 데이터를 수정할 때 생기는 갱신 유실을 재현하고, 버전 컬럼으로 막아 보는 실습입니다.

## 실행

Java 17과 Docker가 필요합니다.

```bash
docker compose up -d --wait
./gradlew test
```

## 결과

A와 B가 모두 version 0을 읽은 뒤, A가 먼저 수정하고 커밋합니다.

| 상황 | B의 수정 결과 | 최종 데이터 |
|---|---|---|
| 버전 조건 없음 | 1행 | B의 설정, version 0 |
| 버전 조건 있음 | 0행 | A의 설정, version 1 |
| 버전 조건 있음, `innodb_snapshot_isolation=ON` | 1020 오류 | A의 설정, version 1 |

버전 조건은 [StudySettingDao](src/main/java/lab/optimisticlock/StudySettingDao.java)에, 테스트는 [OptimisticLockTest](src/test/java/lab/optimisticlock/OptimisticLockTest.java)에 있습니다.
