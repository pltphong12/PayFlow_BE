# Phase 5 — Bước 4: QR Payment Saga

**Checkpoint 6/6** kiểm tra luồng thanh toán QR từ API nội bộ đến recovery,
bao gồm các lần gửi lại đồng thời và lỗi khi lưu kết quả sau khi tiền đã thay đổi.

## Theo dõi một khoản thanh toán 50.000đ

Ở bước 6 của Phase 5, Merchant Service sẽ xác nhận QR rồi gửi thông tin thanh toán
cho Transaction Service. Ở bước 4, ta bắt đầu từ lúc Transaction Service nhận lệnh.

1. Transaction Service tra `Idempotency-Key`. Nếu đây là lần đầu, service lưu
   giao dịch `PENDING` và hai step `DEBIT_SENDER`, `CREDIT_MERCHANT_PENDING`
   trong cùng một transaction PostgreSQL. Đây là dữ liệu để recovery tiếp tục
   sau khi ứng dụng khởi động lại.
2. Transaction Service yêu cầu Wallet Service trừ 50.000đ từ ví Customer.
   Wallet ghi số dư và ledger `DEBIT` cùng lúc. Khi nhận xác nhận, Transaction
   Service ghi step debit thành `SUCCESS`.
3. Transaction Service gửi cùng `transactionId` và số tiền cho Merchant Service.
   Merchant cộng 50.000đ vào `pending_balance` và ghi dấu đã xử lý giao dịch.
4. Khi nhận xác nhận credit, Transaction Service lưu step credit `SUCCESS`,
   giao dịch `COMPLETED` và event outbox trong cùng một lần commit.

Nếu Merchant từ chối credit với lỗi 4xx xác định, Transaction Service lưu
`COMPENSATING` rồi yêu cầu Wallet hoàn 50.000đ. Chỉ sau khi xác nhận hoàn tiền
thành công mới ghi `FAILED`. Nếu lần hoàn tiền bị timeout, recovery tiếp tục hoàn tiền.

Nếu credit bị timeout hoặc 5xx, Merchant có thể đã cộng tiền trước khi mất phản hồi.
Transaction Service giữ `PENDING`, trả 503 và recovery gửi lại lệnh credit với
cùng `transactionId`. Merchant dùng ID đó để nhận ra lần gọi lặp.

## Checkpoint 1 — Đọc một dòng trong bảng transactions

| Loại | sender_user_id | receiver_user_id | merchant_id | qr_id |
|---|---|---|---|---|
| TRANSFER | Customer A | Customer B | NULL | NULL |
| QR_PAYMENT | Customer A | NULL | Cửa hàng M | Mã Q |

Đọc `V3__add_qr_payment_support.sql` từ trên xuống. Khi bỏ `NOT NULL` trên
`receiver_user_id`, constraint `transactions_receiver_check` đảm nhận việc kiểm
tra người nhận theo loại. Với P2P, điều kiện `receiver_user_id IS NOT NULL` rất
quan trọng vì PostgreSQL cho phép biểu thức CHECK trả về NULL.

Trong `TransferTransaction.qrPayment(...)`, Java tạo ID và trạng thái `PENDING`
trong bộ nhớ. Checkpoint 3 mới lưu giao dịch và hai step. Làm thử với
`QrPaymentPersistenceTest` để xem dòng QR đã lưu và hai trường hợp PostgreSQL từ chối.

```powershell
mvn -B -ntp -pl services/transaction-service -am "-Dtest=QrPaymentPersistenceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

## Checkpoint 2 — Theo dấu lệnh cộng 50.000đ

Mở `MerchantServiceClientTest` và đọc test
`creditPendingSendsTransactionIdAndAmountAndReturnsMerchantBalance` cùng với
`MerchantServiceClient.creditPending(...)`. Test mô phỏng Merchant bằng
`MockRestServiceServer` nên bạn có thể chạy riêng mà không cần Docker.

1. Từ giao dịch ở checkpoint 1, lấy `payment.getMerchantId()`, `payment.getId()`
   và `payment.getAmount()`. Đối số thứ hai là ID giao dịch đã dùng để debit ví.
2. Client đặt `merchantId` vào URL và chuyển hai giá trị còn lại thành JSON.
   Khi chạy từ IDE, địa chỉ mặc định là `http://localhost:8084`. Profile Docker
   dùng `http://merchant-service:8084`. Biến môi trường `MERCHANT_SERVICE_URI`
   có thể ghi đè cả hai.
3. `InternalMerchantBalanceController` nhận lệnh, kiểm tra amount rồi gọi
   `MerchantBalanceMutationService.creditPending`. Merchant lưu số dư và dấu
   đã xử lý cặp `(merchantId, transactionId)` trong cùng một lần commit.

Ví dụ request với ID minh họa

```http
PUT /api/v1/merchants/internal/11111111-1111-4111-8111-111111111111/balances/pending/credit
Content-Type: application/json

{"transactionId":"22222222-2222-4222-8222-222222222222","amount":50000.00}
```

Nếu cửa hàng đang có 70.000đ chờ quyết toán, phản hồi sẽ chứa tổng 120.000đ.
Client đọc `ApiResponse.data` và kiểm tra đúng cửa hàng, số dư và version.

```json
{
  "success": true,
  "code": 200,
  "data": {
    "merchantId": "11111111-1111-4111-8111-111111111111",
    "pendingBalance": 120000.00,
    "version": 3
  }
}
```

Giả sử Merchant đã commit nhưng phản hồi bị mất. Lần gọi lại với cùng ID và
số tiền sẽ trả số dư hiện tại. Nếu cửa hàng vừa nhận thêm 10.000đ từ giao dịch
khác, số dư trả về có thể là 130.000đ. Vì vậy client kiểm tra phản hồi hợp lệ
thay vì so sánh tổng số dư với 50.000đ.

| Kết quả HTTP | Client trả về hoặc ném lỗi | Saga sẽ xử lý ở checkpoint 3 |
|---|---|---|
| 200 hợp lệ | `MerchantBalanceMutationResponse` | Ghi credit thành công và hoàn tất giao dịch |
| 4xx từ chối xác định | `HttpClientErrorException` | Chuyển sang `COMPENSATING` và hoàn tiền |
| 5xx | `HttpServerErrorException` | Giữ trạng thái để recovery, trả 503 |
| Timeout | `ResourceAccessException` | Giữ trạng thái để recovery, trả 503 |
| Phản hồi trống, sai cửa hàng hoặc JSON lỗi | `RestClientException` | Chưa đủ dữ liệu để xác nhận credit, trả 503 |

Client chờ tối đa 2 giây để kết nối và 5 giây khi đọc phản hồi. Mỗi lần gọi
gửi một lệnh. Saga và recovery sẽ quyết định khi nào gọi lại.

```powershell
mvn -B -ntp -pl services/transaction-service -am "-Dtest=MerchantServiceClientTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

## Checkpoint 3 — Theo dõi Saga trong PostgreSQL

Mở `QrPaymentSagaIntegrationTest` và đặt breakpoint ở `saga.pay(request, key)`
trong test `paymentCommitsEachStepBeforeTheNextCallAndReplayDoesNotMoveMoney`.
Test dùng PostgreSQL thật qua Testcontainers và giả lập hai HTTP client.
Ví Customer có 80.000đ, cửa hàng có 70.000đ chờ quyết toán.

1. `pay` tra `Idempotency-Key` rồi tìm ví của Customer. Nếu key mới,
   `createPendingQrPayment` lưu giao dịch và hai step trong cùng một lần commit.
2. `debit` gửi 50.000đ cùng `transactionId` cho Wallet. Khi Wallet xác nhận
   số dư còn 30.000đ, `markDebitSuccess` lưu kết quả trước khi gọi Merchant.
3. `creditMerchant` dùng lại ID đó để yêu cầu Merchant cộng 50.000đ.
   Sau khi Merchant xác nhận tổng pending là 120.000đ, `markCreditSuccessAndComplete`
   lưu step credit, trạng thái giao dịch và event `QrPaymentFinished` cùng lúc.

| Thời điểm | transactions.status | DEBIT_SENDER | CREDIT_MERCHANT_PENDING | Outbox |
|---|---|---|---|---|
| Trước khi gọi Wallet debit | PENDING | PENDING | PENDING | Trống |
| Trước khi gọi Merchant | PENDING | SUCCESS | PENDING | Trống |
| Merchant xác nhận | COMPLETED | SUCCESS | SUCCESS | COMPLETED |
| Merchant từ chối, trước khi hoàn tiền | COMPENSATING | SUCCESS | FAILED | Trống |
| Wallet xác nhận đã hoàn tiền | FAILED | COMPENSATED | FAILED | FAILED |

Mỗi hàng thể hiện trạng thái đã commit. Hai lời gọi HTTP nằm giữa các lần commit.
Nếu Merchant timeout, dữ liệu dừng ở hàng thứ hai. Nếu hoàn tiền timeout,
dữ liệu dừng ở hàng thứ tư. Cả hai trả 503 để báo kết quả chưa xác định.
Nếu Wallet từ chối debit ngay từ đầu, Saga ghi FAILED và dừng trước lệnh credit.

Gọi lại `pay` với cùng key và dữ liệu sẽ đọc kết quả đã lưu. Giao dịch hoàn tất
trả cùng ID, giao dịch thất bại trả 409, giao dịch dang dở trả 503. Đổi người trả,
cửa hàng, QR, số tiền hoặc loại giao dịch với cùng key sẽ nhận 409. Nếu hai lệnh
đến cùng lúc, ràng buộc UNIQUE trên key chỉ cho một lệnh tạo giao dịch.

```powershell
mvn -B -ntp -pl services/transaction-service -am "-Dtest=QrPaymentSagaIntegrationTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

## Checkpoint 4 — Tiếp tục giao dịch sau khi mất phản hồi

Giả sử Merchant đã cộng 50.000đ nhưng phản hồi về Transaction Service bị mất.
Customer đã bị trừ tiền. PostgreSQL lưu `PENDING`, debit `SUCCESS` và credit
`PENDING`. Khi Customer gửi lại cùng key, `pay` đọc trạng thái và trả 503.
Lượt recovery tiếp theo sẽ gửi lại lệnh credit với **cùng transactionId**.
Merchant nhận ra lần gọi lặp và trả về số dư hiện tại. Saga có thể ghi
`COMPLETED` và một event `QrPaymentFinished`.

1. `SagaRecoverySchedule.recoverIncompleteSagas` chạy mỗi 5 giây theo cấu hình
   mặc định. Mỗi lượt lấy tối đa 100 giao dịch đủ điều kiện, gồm cả P2P và QR.
2. `SagaRecoveryService.resume` chọn nhánh theo `type`. Với QR, nó chuyển
   `transactionId` sang `QrPaymentSagaService.resume`.
3. `claimQrRecovery` khóa dòng trong PostgreSQL, đọc trạng thái mới nhất và
   đặt hạn xử lý. Lần commit này giải phóng khóa trước khi gọi HTTP.
4. `resume` chọn lệnh theo bảng dưới đây. Các lệnh dùng chung hàm với `pay`.

| Trạng thái giao dịch | DEBIT_SENDER | Lệnh tiếp theo |
|---|---|---|
| PENDING | PENDING | Gửi lại debit. Khi Wallet xác nhận, gửi credit Merchant |
| PENDING | SUCCESS | Chỉ gửi credit Merchant |
| COMPENSATING | SUCCESS | Chỉ hoàn tiền vào ví Customer |
| COMPLETED hoặc FAILED | Bất kỳ | Dừng |

Nếu Merchant từ chối credit với lỗi 4xx xác định, Saga ghi `COMPENSATING` rồi
hoàn tiền. Nếu gặp timeout hoặc 5xx, Saga giữ trạng thái để lượt sau thử lại.
Khi Wallet xác nhận hoàn tiền, Saga ghi `FAILED` và event trong cùng lần commit.

Migration V4 thêm `qr_recovery_after`. Mỗi lần xử lý QR giữ quyền thực hiện
trong 60 giây. Khi hàm kết thúc, khối `finally` trả quyền ngay. Nếu ứng dụng
dừng đột ngột, scheduler có thể tiếp tục sau khi hết hạn. Thời gian này là
giới hạn giữ quyền xử lý, khác với thời gian chờ HTTP của Wallet và Merchant
(2 giây kết nối, 5 giây đọc). Nếu một lệnh kéo dài quá hạn, participant vẫn
phải nhận diện lệnh lặp qua `transactionId`.

Đặt breakpoint trong test `recoveryRetriesOnlyMerchantCreditAndIgnoresStaleSnapshot`.
Test gọi scheduler một lần rồi đưa lại bản ghi cũ cho recovery. Bạn sẽ thấy
**một lần debit, hai lần gọi credit, một event**. Test `expiredExecutionAfterCrashResumesFromPersistedDebit`
giả lập ứng dụng dừng sau debit bằng cách cho thời hạn trong PostgreSQL hết hiệu lực.
Test `concurrentRecoveryWorkersCannotBothSendCredit` giữ lệnh credit đầu tiên
đang chờ để kiểm tra lượt recovery thứ hai.

## Checkpoint 5 — Merchant gọi Transaction Service

Ở checkpoint này, bạn có thể theo dõi luồng bằng `MockMvc`. Đến bước 6 của
Phase 5, Merchant Service sẽ xác nhận QR rồi gọi Transaction Service trực tiếp.
Merchant lấy `senderUserId` từ Customer đã xác thực và lấy `merchantId`, `qrId`,
`amount` từ QR đã kiểm tra. Gateway chỉ định tuyến API P2P của Transaction Service.

Hai API nội bộ dùng chung hai header.

- `X-Internal-Token` xác thực Merchant Service. Cấu hình cùng một giá trị riêng
  cho hai service qua `QR_PAYMENT_INTERNAL_TOKEN`. Khi chạy từ IDE, đặt biến
  môi trường trong cấu hình chạy. Docker Compose đọc giá trị từ `infrastructure/.env`.
  Nếu chưa cấu hình, API trả 503. Token thiếu hoặc sai trả 401.
- `Idempotency-Key` nhận tối đa 255 ký tự và phải có nội dung. Merchant giữ
  nguyên key cho mọi lần gửi lại và tra cứu của cùng một lần thanh toán.

Ví dụ Merchant gửi lệnh thanh toán 50.000đ đến Transaction Service ở cổng 8083.

```http
POST /api/v1/transactions/internal/qr-payments
Content-Type: application/json
X-Internal-Token: <QR_PAYMENT_INTERNAL_TOKEN>
Idempotency-Key: qr-payment-1

{
  "senderUserId": "33333333-3333-4333-8333-333333333333",
  "merchantId": "11111111-1111-4111-8111-111111111111",
  "qrId": "44444444-4444-4444-8444-444444444444",
  "amount": 50000.00
}
```

`InternalQrPaymentController.pay` kiểm tra dữ liệu rồi gọi `QrPaymentSagaService.pay`.
Khi thành công, POST trả 200 với `ApiResponse.data` chứa ID và trạng thái
`COMPLETED`. Cùng key và dữ liệu trả lại cùng giao dịch. Cùng key nhưng đổi
dữ liệu hoặc loại giao dịch trả 409. Dữ liệu không hợp lệ trả 400.

Nếu POST trả 503 hoặc mất phản hồi, Merchant có thể chưa biết `transactionId`.
Gửi GET với cùng key để đọc trạng thái mà không chạy lại Saga.

```http
GET /api/v1/transactions/internal/qr-payments/status
X-Internal-Token: <QR_PAYMENT_INTERNAL_TOKEN>
Idempotency-Key: qr-payment-1
```

| Kết quả tra cứu | Ý nghĩa |
|---|---|
| 200, `PENDING` | Đang chờ xác nhận debit hoặc credit |
| 200, `COMPENSATING` | Đang chờ hoàn tiền |
| 200, `COMPLETED` | Merchant đã xác nhận credit |
| 200, `FAILED` | Debit bị từ chối hoặc Wallet đã xác nhận hoàn tiền |
| 404 | Chưa tìm thấy giao dịch QR với key này. Key P2P cũng trả 404 |

Nếu GET trả 404 sau mất phản hồi, lần POST đầu có thể vẫn đang xử lý.
Khi thử lại, giữ nguyên key và payload để tránh tạo giao dịch thứ hai.

Đặt breakpoint trong `statusByKeyTracksRecoveryAfter503WithoutRunningAnotherPayment`.
Test giả lập Merchant mất phản hồi, đọc `PENDING`, chạy recovery và đọc
`COMPLETED`. Hai lần GET chỉ đọc PostgreSQL. Test kiểm tra Wallet nhận đúng
một lệnh debit và Merchant nhận hai lệnh credit với cùng ID.

## Checkpoint 6 — Kiểm tra khi gửi lại lệnh và khi lưu kết quả thất bại

Mở `QrPaymentSagaIntegrationTest` và đọc test
`simultaneousPostsWithSameKeyMoveMoneyOnlyOnce`. Hai POST cùng key đều đi qua
lần tra cứu đầu tiên khi chưa có giao dịch. `CyclicBarrier` giữ cả hai tại bước
tìm ví cho đến khi cả hai đã tới. PostgreSQL chỉ cho một lệnh tạo giao dịch
vì `idempotency_key` là UNIQUE. Lệnh còn lại đọc kết quả của giao dịch đó.

Nếu giao dịch đã hoàn tất, cả hai POST có thể trả 200 với cùng ID. Nếu lệnh
thứ hai đọc lúc giao dịch còn xử lý, nó trả 503. Trong cả hai trường hợp,
test kiểm tra một giao dịch, hai step, một lệnh debit, một lệnh credit và một
event Outbox. Bước 6 của Phase 5 sẽ kiểm tra hai Customer xác nhận cùng QR
với các key khác nhau.

### Khi tiền đã thay đổi nhưng Transaction Service chưa ghi được kết quả

Các test thêm tạm một ràng buộc CHECK vào PostgreSQL của Testcontainers để
buộc lần commit tiếp theo thất bại. Sau khi kiểm tra dữ liệu đã rollback,
test gỡ ràng buộc và gọi recovery. API trả 503 để Merchant tra cứu bằng key cũ.

| Lần ghi thất bại | Trạng thái còn trong DB | Recovery dùng lại cùng transactionId |
|---|---|---|
| Lưu debit sau khi Wallet xác nhận | PENDING, debit PENDING | Gửi lại debit rồi credit Merchant |
| Ghi Outbox sau khi Merchant xác nhận | PENDING, debit SUCCESS, credit PENDING | Gửi lại credit Merchant |
| Ghi Outbox sau khi Wallet hoàn tiền | COMPENSATING, credit FAILED | Gửi lại lệnh hoàn tiền |

Đặt breakpoint trong `outboxWriteFailureAfterMerchantConfirmationRollsBackCompletionAndRecovers`.
Khi Outbox bị từ chối, PostgreSQL rollback cả `COMPLETED` và step credit.
Recovery gửi lại lệnh với đúng ID cũ. Cuối cùng chỉ có một event `QrPaymentFinished`.

Test Saga giả lập HTTP. Hai test PostgreSQL ở service nhận lệnh kiểm tra số tiền
thực tế trong database riêng của từng service.

- `WalletMutationServiceJpaTest.replayedDebitAndRefundKeepOneLedgerEntryPerOperation`
  trừ 50.000đ hai lần với cùng ID. Số dư từ 80.000đ còn 30.000đ. Hai lần gọi
  hoàn tiền đưa số dư về 80.000đ, ledger có đúng một DEBIT và một CREDIT cho ID đó.
- `MerchantBalanceMutationServiceJpaTest.concurrentRetriesWithSameTransactionCreditPendingOnlyOnce`
  gửi đồng thời hai lệnh credit 50.000đ. Pending tăng đúng 50.000đ và chỉ có
  một bản ghi mutation.

## File mới trong Transaction Service

Đường dẫn Java dưới `src/main/java/com/payflow/transaction/`:

| File | Vai trò |
|---|---|
| `client/MerchantServiceClient.java` | HTTP credit pending theo contract bước 3 |
| `client/dto/MerchantPendingBalanceCreditRequest.java` | Contract transactionId + amount |
| `client/dto/MerchantBalanceMutationResponse.java` | Contract merchantId + pendingBalance + version |
| `dto/request/CreateQrPaymentRequest.java` | Command nội bộ và validation |
| `dto/response/QrPaymentResponse.java` | Trạng thái thanh toán đã persist |
| `controller/InternalQrPaymentController.java` | API nội bộ create/status, không route qua Gateway |
| `service/QrPaymentSagaService.java` | Debit, credit pending, compensation và idempotency |

Test HTTP nằm ở `src/test/java/com/payflow/transaction/client/MerchantServiceClientTest.java`.
Test Saga nằm ở `src/test/java/com/payflow/transaction/service/QrPaymentSagaIntegrationTest.java`.
Test controller nằm ở `src/test/java/com/payflow/transaction/controller/InternalQrPaymentControllerTest.java`.
Test Gateway nằm ở `services/api-gateway/src/test/java/com/payflow/gateway/InternalQrPaymentRouteTest.java`.

Migration: `V3__add_qr_payment_support.sql` và `V4__add_qr_recovery_deadline.sql`
trong `src/main/resources/db/migration/`.
Test schema: `src/test/java/com/payflow/transaction/entity/QrPaymentPersistenceTest.java`.

## Checkpoint triển khai và file hiện có cần sửa

1. **Schema + entity:** đối chiếu `TransactionType`, `SagaStepName`,
   `TransferTransaction` và V3 với bảng ví dụ phía trên. Kiểm tra bằng PostgreSQL.
2. **Client:** chạy `MerchantServiceClientTest` và đối chiếu request với endpoint Merchant.
   Contract Merchant hiện giới hạn amount 10 chữ số phần nguyên, 2 chữ số thập phân.
3. **Persistence + orchestration:** theo dõi `QrPaymentSagaService.pay`,
   `TransferSagaStateService` và event `QrPaymentFinished` trong test tích hợp.
4. **Recovery:** theo dõi `SagaRecoverySchedule`, `SagaRecoveryService.resume`
   và `QrPaymentSagaService.resume` trong các test ở checkpoint 4.
5. **Internal API:** đối chiếu POST và GET theo cùng key trong test 503 ở trên.
6. **Test:** đối chiếu số lần gọi trong test Saga với số lần thay đổi số dư
   trong test Wallet và Merchant. Chạy cả bộ P2P và Outbox.

Luồng cần đạt: persist PENDING → debit Customer → credit Merchant pending → COMPLETED.
Credit 4xx xác định → COMPENSATING → refund xác nhận → FAILED.
Timeout/5xx giữ recoverable state và trả 503; retry dùng lại transactionId.
Idempotency so sánh cả type, sender, merchant, qrId và amount; cùng key khác payload
phải conflict. Phân biệt qrId với operation key để phối hợp retry ở bước 6.

## Kiểm tra khi triển khai xong

```powershell
mvn -B -ntp verify
git diff --check
```

Integration test cần Docker/PostgreSQL Testcontainers. Kết quả kiểm thử và trạng
thái bàn giao nằm trong `Phase_5_Implementation_Plan.md`.
