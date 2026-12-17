# DeliveryRequestsChanged

## 발생

- 발행자: [`RegisterDeliveryService#register`](../../src/main/java/setty/delivery/application/RegisterDeliveryService.java), [`DeliveryLifecycleService#accept`](../../src/main/java/setty/delivery/application/DeliveryLifecycleService.java), [`DeliveryLifecycleService#cancel`](../../src/main/java/setty/delivery/application/DeliveryLifecycleService.java), [`DeliveryLifecycleService#cancelAssignment`](../../src/main/java/setty/delivery/application/DeliveryLifecycleService.java)
- 상황: 새 배송 요청이 생성되거나, 요청이 기사에게 수락되거나, `REQUESTED` 요청이 취소되거나, 기사가 배차를 취소해 요청이 다시 열려 기사에게 보이는 목록이 바뀔 때 발행한다. 기존 요청을 재등록하거나 이미 취소된 요청을 다시 처리할 때는 발행하지 않는다.
- 전달 값: [이벤트 클래스](../../src/main/java/setty/delivery/application/DeliveryRequestsChanged.java)에 바뀐 배송 ID와 출발 칸, 도착 칸을 담는다. 수락과 배차 취소에는 배차가 바뀐 기사 ID도 담는다. 요청의 내용과 상태는 담지 않으므로 수신자가 현재 상태를 읽는다.

## Fanout

| 수신자 | 처리 |
| --- | --- |
| [`BundleCandidateService#on`](../../src/main/java/setty/delivery/application/BundleCandidateService.java) | 발행 트랜잭션 커밋 후 바뀐 요청의 칸만 다시 읽는다. 그 출발 칸에 있는 기사와 배차가 바뀐 기사 중 묶음 후보가 달라진 기사에게만 `bundle-candidates-changed`를 보내게 한다. |
| [`DeliveryRequestEventStream#on`](../../src/main/java/setty/delivery/api/DeliveryRequestEventStream.java) | 발행 트랜잭션 커밋 후 배송 ID를 전송 스레드에 넘긴다. 전송 스레드는 한 개이며 배송의 현재 상태를 읽어 연결된 기사에게 차례로 보낸다. 보내는 이벤트는 [아래](#기사에게-보내는-sse-이벤트)와 같다. 연결 전송 오류는 해당 구독자를 제거하고, 그 밖의 처리 오류는 로그에 기록한다. |

## 기사에게 보내는 SSE 이벤트

`GET /api/delivery/requests/events`에 `payload=true`를 붙인 연결만 바뀐 내용을 받는다. 붙이지 않은 연결은 항상 `delivery-requests-changed`를 받고 목록을 다시 조회한다.

| 이벤트 | 보낼 때 | 데이터 |
| --- | --- | --- |
| `delivery-request-upserted` | 지금 수락할 수 있는 요청이다. | 목록 API의 한 줄과 같다. |
| `delivery-request-removed` | 더는 수락할 수 없는 요청이다. | `deliveryId` |
| `delivery-requests-changed` | 현재 상태를 읽지 못했거나 `payload=true`가 아닌 연결이다. | `{}` |

이벤트는 저장하지 않는다. 연결이 끊긴 동안의 변경은 다시 연결한 뒤 목록을 조회해 반영한다.

## 다음 확인할 이벤트 문서

- 현재 코드에서 확인한 후속 이벤트 문서 없음.
