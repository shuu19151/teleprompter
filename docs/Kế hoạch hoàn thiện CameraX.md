# Kế hoạch hoàn thiện CameraX

## Phạm vi và trạng thái hiện tại

Kế hoạch này thuộc branch `android/camerax-video` và được hoàn thành trước khi bắt đầu redesign giao diện lớn. Không thay đổi định dạng dữ liệu bài đọc hoặc bản ghi âm hiện có.

Đã xác minh trên Xiaomi 14T:

- Camera trước và sau đều preview, Flip và quay được.
- MP4 được lưu qua MediaStore tại `Movies/Teleprompter` với `is_pending=0`.
- Hai camera chọn FHD 1920×1080, video H.264 và audio AAC stereo 48 kHz.
- Flip bị vô hiệu hóa trong lúc recording và không làm đổi lens.
- FHD được ưu tiên, HD 1280×720 là lựa chọn thứ hai. Chưa thể kích hoạt HD thực tế trên Xiaomi 14T vì cả hai lens đều hỗ trợ FHD.

## Blocker kỹ thuật cần sửa trước

Thứ tự thực hiện bắt buộc: **mất video khi về Home → sai tốc độ cuộn → state machine → hướng video và lifecycle → quyền truy cập**.

### 1. Về Home có thể mất video

Trên Android 10 trở lên, lifecycle `ON_STOP` có thể chạy trước `Activity.onStop()`. CameraX có thể ngắt nguồn trước khi ứng dụng gọi `Recording.stop()`, trả `ERROR_SOURCE_INACTIVE`, rồi nhánh xử lý lỗi hiện tại xoá MediaStore entry dù file đã có dữ liệu hợp lệ.

**Hướng sửa:**

- Yêu cầu Stop từ `onPause()` trước khi CameraX source trở thành inactive; việc gọi phải idempotent.
- Không xoá MediaStore entry chỉ dựa trên `VideoRecordEvent.Finalize.hasError()`.
- Trước khi xoá, kiểm tra output URI, dung lượng và/hoặc duration có dữ liệu hợp lệ hay không.
- Phân biệt file không có dữ liệu với file đã quay được nhưng finalize do `ERROR_SOURCE_INACTIVE`.
- Kiểm thử Home, khóa màn hình, app khác che camera và dừng ngay khi Activity mất foreground trên Xiaomi 14T.

### 2. Thanh Speed gần như vô tác dụng

Phép tính hiện tại ép delta của từng frame thành số nguyên và tối thiểu 1 px. Vì vậy nhiều mức Speed cho cùng tốc độ, đặc biệt trên màn hình 120 Hz hoặc 144 Hz.

**Hướng sửa:**

- Lưu accumulator dạng `Float` cho phần pixel lẻ giữa các frame.
- Mỗi frame cộng `speedPxPerSecond × deltaSeconds`; chỉ gọi `scrollBy()` khi accumulator đạt ít nhất 1 px và giữ lại phần dư.
- Tính tốc độ theo density-independent pixel rồi đổi sang px theo `displayMetrics.density`.
- Khớp mapping với reader hiện tại: `speed × 2.5 dp/giây`.
- Reset timestamp và accumulator khi Run/Pause, đổi bài hoặc Activity mất foreground.
- Kiểm thử nhiều mức Speed trên màn hình 60 Hz và chế độ refresh rate cao của Xiaomi 14T.

### 3. Video có thể sai hướng sau khi xoay

Manifest đang giữ Activity bằng `configChanges`, nhưng `VideoCapture.targetRotation` không tự được cập nhật đúng cho recording tiếp theo sau khi bind.

**Hướng sửa:**

- Đọc rotation hiện tại từ display và gán `videoCapture.targetRotation` ngay trước `prepareRecording()`/`start()`.
- Khoá orientation từ lúc bắt đầu `Starting` đến khi nhận `Finalize`.
- Mở khoá orientation sau Finalize, kể cả nhánh lỗi.
- Kiểm thử xoay trước khi Record; khi đang Recording/Saving thì orientation không đổi.

## Đối chiếu code hiện tại

| Hạng mục | Hiện trạng | Việc cần làm |
| --- | --- | --- |
| Khoá Record khi `Starting` | Chưa có; lần bấm thứ hai có thể yêu cầu dừng trước `Start` | Thêm state `Starting`, khóa Record/Flip đến `Start` hoặc `Finalize` |
| `Recording`, đồng hồ và `Saving…` | Chưa có | Làm trong Bước 2 |
| Lỗi đồng bộ khi `start()` | Chưa có `try/catch` | Khôi phục UI và dọn output chưa dùng nếu prepare/start ném lỗi |
| Back khi đang quay | Thoát ngay | Hiện xác nhận dừng/lưu hoặc tiếp tục quay |
| Giữ màn hình sáng | Chưa có | Bật `FLAG_KEEP_SCREEN_ON` trong màn hình camera và bỏ khi Activity kết thúc |
| Từ chối camera | Toast rồi đóng | Thêm Retry và mở App settings |
| Từ chối microphone | Vẫn quay không tiếng nhưng không báo | Hiện nhãn `No microphone` trước Record |
| FHD → HD | Đã đúng | Giữ nguyên và thêm test cho selector |
| Mở camera khi đang ghi âm | Đã chặn kèm thông báo | Giữ hành vi này trong scope hiện tại; không tự finalize bản ghi âm |
| Camera feature trong manifest | `camera.any required=true` | Đổi thành `required=false` để thiết bị không camera vẫn cài và dùng phần ghi âm |
| Khung chữ khi landscape | Cố định 260dp | Tính theo vùng khả dụng để không đè top bar hoặc controls |

## Bước 2 — Trạng thái ghi hình và lưu video

**Mục tiêu:** người dùng luôn biết camera đang chuẩn bị, đang quay, đang dừng hay đã lưu xong; không thể thực hiện thao tác gây xung đột trong lúc CameraX finalize file.

- Dùng state machine rõ ràng: `Ready → Starting → Recording → Saving → Ready/Error`.
- Thêm dải trạng thái nhỏ gồm chấm đỏ, nhãn `Recording` và đồng hồ `mm:ss`.
- Khi bấm Record: vào `Starting`, khóa Record/Flip; chỉ đổi thành Stop và bắt đầu đồng hồ sau `VideoRecordEvent.Start`.
- Khi bấm Stop: đổi trạng thái thành `Saving…`, vô hiệu hóa Record/Flip cho đến `VideoRecordEvent.Finalize`.
- Bọc `prepareRecording()` và `start()` bằng `try/catch`; mọi lỗi phải đưa UI về trạng thái có thể thử lại.
- Khi lưu thành công: thông báo vị trí `Movies/Teleprompter`; không tự mở Gallery.
- Khi lưu lỗi: hiển thị lỗi có thể hiểu được và xoá MediaStore entry hỏng.
- Giữ Run/Pause text độc lập với Record/Stop; Stop video sẽ dừng cuộn chữ.
- Không để nhãn, đồng hồ hoặc nút đè lên nội dung đọc, status bar, navigation bar hay display cutout.

**File dự kiến:**

- `teleprompter/src-tauri/gen/android/app/src/main/java/com/shuu19151/teleprompter/VideoPromptActivity.kt`
- `teleprompter/src-tauri/gen/android/app/src/main/java/com/shuu19151/teleprompter/AndroidDocumentsPlugin.kt`
- `teleprompter/src-tauri/gen/android/app/src/main/AndroidManifest.xml`
- `teleprompter/src-tauri/gen/android/app/build.gradle.kts`
- `teleprompter/src/reading/reader-view.js`

**Xong khi:**

- Trạng thái chuyển đúng theo chuỗi `Ready → Starting → Recording → Saving → Ready`.
- Bấm Record/Stop liên tục không tạo hai recording hoặc làm nút bị kẹt.
- MP4 thành công có `is_pending=0`; MP4 lỗi không để lại mục rác trong MediaStore.
- Camera trước và sau đều hiển thị cùng một trạng thái và đồng hồ.

## Bước 3 — Lifecycle và gián đoạn

**Mục tiêu:** file video vẫn được finalize an toàn khi Activity mất foreground hoặc người dùng rời màn hình.

- Xử lý Back khi đang quay bằng hộp xác nhận: tiếp tục quay hoặc dừng và lưu.
- Nếu app vào background, màn hình bị khóa hoặc có Activity khác che lên: yêu cầu Stop trước khi CameraX unbind lifecycle, sau đó chờ Finalize.
- Không gọi `finish()` trong khi video còn ở trạng thái `Saving…`.
- Cập nhật `videoCapture.targetRotation` ngay trước khi quay; khoá orientation từ `Starting` đến `Finalize`.
- Trước khi quay, tính lại chiều cao vùng chữ từ vùng khả dụng; không dùng cố định 260dp trong landscape.
- Bật `FLAG_KEEP_SCREEN_ON` khi màn hình camera hoạt động và bỏ flag khi kết thúc.
- Giải phóng `Recording`, camera provider, callback cuộn chữ và timer đúng một lần.
- Khi quay bị gián đoạn bởi CameraX, hiển thị nguyên nhân phù hợp và đưa UI về trạng thái có thể thử lại.

**Kịch bản kiểm thử bắt buộc:**

1. Back khi đang quay.
2. Home rồi quay lại app.
3. Khóa/mở khóa màn hình.
4. Xoay dọc/ngang trước khi quay và trong khi quay.
5. Mở ứng dụng khác che camera rồi quay lại.
6. Dừng quay và rời Activity ngay trong lúc finalize.

**Xong khi:**

- Không crash, không recording chạy ngầm ngoài ý muốn và không có MP4 `is_pending=1` bị bỏ lại.
- File được lưu có thể phát, thời lượng hợp lệ và audio/video kết thúc gần nhau.
- Quay lại màn hình camera có thể bắt đầu recording mới mà không cần khởi động lại app.

## Bước 4 — Quyền truy cập, thiết bị và lỗi

**Mục tiêu:** app hoạt động rõ ràng khi thiếu quyền microphone/camera hoặc camera không hỗ trợ cấu hình mong muốn.

- Camera bị từ chối: giải thích camera là bắt buộc, cho phép thử lại hoặc mở App settings; không hiển thị preview đen vô hạn.
- Microphone bị từ chối: vẫn cho quay video không âm thanh và hiển thị nhãn `No microphone` trước khi Record.
- Quyền bị thu hồi trong Settings: kiểm tra lại mỗi lần Activity resume.
- Camera trước/sau không tồn tại: ẩn hoặc vô hiệu hóa Flip thay vì để bind thất bại.
- Đặt `uses-feature android.hardware.camera.any` thành `required="false"`; thiết bị không camera vẫn cài và dùng phần ghi âm.
- Chỉ chọn chất lượng theo thứ tự FHD 1080p → HD 720p; nếu lens không hỗ trợ cả hai, vô hiệu hóa Record và giải thích lỗi.
- Bind camera hoặc MediaStore thất bại: UI trở về trạng thái có thể thử lại, không giữ nút ở `Saving…`.
- Ghi log đủ thông tin kỹ thuật cho debug nhưng không ghi nội dung bài đọc hoặc dữ liệu nhạy cảm.

**Ma trận kiểm thử:**

| Camera | Microphone | Kết quả mong đợi |
| --- | --- | --- |
| Cho phép | Cho phép | MP4 có video và AAC audio |
| Cho phép | Từ chối | MP4 chỉ có video, UI báo không có microphone |
| Từ chối | Bất kỳ | Không mở recording; có hướng dẫn cấp quyền |
| Bị thu hồi khi app đang nền | Bất kỳ | Kiểm tra lại khi resume, không crash |
| Lens hỗ trợ FHD | Cho phép | Quay 1920×1080 |
| Lens chỉ hỗ trợ HD | Cho phép | Quay 1280×720 |
| Lens không hỗ trợ FHD/HD | Bất kỳ | Record bị vô hiệu hóa với thông báo rõ ràng |

**Xong khi:**

- Các nhánh quyền chính được kiểm thử trên Android thật.
- Camera trước/sau quay được khi quyền hợp lệ; Flip bị khóa trong lúc recording/finalize.
- Không có lỗi permission, bind camera hoặc MediaStore khiến Activity treo hoặc cần force-stop.

## Cổng hoàn thành trước redesign

- Chạy unit tests liên quan, `npm run test:all`, Vite build và APK ARM64 build.
- Kiểm thử offline trên Xiaomi 14T cho camera trước/sau, Record/Stop, audio, MediaStore và các kịch bản lifecycle chính.
- Ghi lại giới hạn kiểm thử: fallback 720p cần thiết bị/lens không hỗ trợ FHD hoặc test double phù hợp; Xiaomi 14T hiện chọn FHD cho cả hai camera.
- Stage và commit CameraX riêng; không đưa thay đổi redesign Library/Reader vào cùng commit.
