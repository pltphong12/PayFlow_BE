# Phase 5 — Bước 4: khung file chuẩn bị

Trạng thái: **chỉ có scaffold và TODO, chưa triển khai QR payment Saga**.
Các class mới chưa đăng ký Spring bean/HTTP route. Các file test mới chỉ chứa
checklist, chưa có test thực thi. Migration `.sql.todo` chưa được Flyway chạy.

## File mới trong Transaction Service

Đường dẫn Java dưới `src/main/java/com/payflow/transaction/`:

| File | Công việc cần hoàn thiện |
|---|---|
| `client/MerchantServiceClient.java` | HTTP credit pending theo contract bước 3 |
| `client/dto/MerchantPendingBalanceCreditRequest.java` | Contract transactionId + amount |
| `client/dto/MerchantBalanceMutationResponse.java` | Contract merchantId + pendingBalance + version |
| `dto/request/CreateQrPaymentRequest.java` | Command nội bộ và validation |
| `dto/response/QrPaymentResponse.java` | Trạng thái thanh toán đã persist |
| `controller/InternalQrPaymentController.java` | API nội bộ create/status, không route qua Gateway |
| `service/QrPaymentSagaService.java` | Debit, credit pending, compensation và idempotency |

Các test scaffold trong `src/test/java/com/payflow/transaction/`:
`client/MerchantServiceClientTest.java`,
`controller/InternalQrPaymentControllerTest.java`,
`service/QrPaymentSagaIntegrationTest.java`.

Migration nháp: `src/main/resources/db/migration/V3__add_qr_payment_support.sql.todo`.
Chỉ đổi sang `.sql` sau khi viết SQL hoàn chỉnh và kiểm tra version tiếp theo.
Không chạy migration rỗng rồi sửa nội dung sau khi Flyway đã ghi checksum.

## Checkpoint triển khai và file hiện có cần sửa

1. **Schema + entity:** mở rộng `TransactionType`, `SagaStepName`,
   `TransferTransaction` và migration forward-only. Hiện receiver_user_id bắt buộc,
   type chỉ có TRANSFER; QR cần merchant_id/qr_id và constraint receiver theo type.
   Giữ nguyên constraint tiền và uniqueness của idempotency key.
2. **Client:** hoàn thiện `MerchantServiceClient`, cấu hình `MERCHANT_SERVICE_URI`
   theo pattern Wallet client; kiểm tra application config/Compose và file env mẫu.
   Contract Merchant hiện giới hạn amount 10 chữ số phần nguyên, 2 chữ số thập phân.
3. **Persistence + orchestration:** mở rộng `TransferSagaStateService` để tạo step,
   chuyển trạng thái và ghi terminal outbox trong cùng local transaction.
   Chốt event QR riêng hoặc contract có type/merchantId; không dùng merchantId như
   receiverUserId trong event P2P. Chỉ thêm event mới sau khi chốt contract này.
4. **Recovery:** sửa `SagaRecoveryService` dispatch theo type, tái sử dụng
   `SagaRecoverySchedule` và query recoverable hiện có. QR credit phải gọi Merchant,
   không lookup ví receiver. Không bật tạo QR transaction trước khi recovery hỗ trợ.
5. **Internal API:** hoàn thiện controller và validation; chốt identity caller,
   key gắn với operation, conflict khi payload khác, và status lookup sau 503.
   Rà `SagaOrchestratorService.getTransfer` để API P2P không đọc nhầm transaction QR.
6. **Test:** triển khai checklist trong các test scaffold, chạy regression P2P/outbox.
   Mock HTTP chỉ chứng minh orchestration; invariant mutation thực tế dựa thêm vào
   test idempotency/ledger Wallet và Merchant bước 3.

Luồng cần đạt: persist PENDING → debit Customer → credit Merchant pending → COMPLETED.
Credit 4xx xác định → COMPENSATING → refund xác nhận → FAILED.
Timeout/5xx giữ recoverable state và trả 503; retry dùng lại transactionId.
Idempotency so sánh cả type, sender, merchant, qrId và amount; cùng key khác payload
phải conflict. Phân biệt qrId với operation key để phối hợp retry ở bước 6.

## Kiểm tra khi triển khai xong

```powershell
mvn -B -ntp -pl services/transaction-service -am test
git diff --check
```

Integration test cần Docker/PostgreSQL Testcontainers. Bước 4 chỉ được đánh dấu
hoàn thành sau khi test Saga QR và regression P2P pass; generate/inspect QR,
atomic confirm, SSE và settlement thuộc các bước sau.
