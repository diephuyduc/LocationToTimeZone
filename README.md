# tzlookup-android

Thư viện Android/Kotlin tra cứu múi giờ offline từ `(lat, lon)` (tối ưu zero-GC, chống OOM, chống ANR), đóng gói sẵn dữ liệu `2026f` (**4.88 MB**).

## 1. Xuất file `.aar` để mang sang project khác
Mở project này trong Android Studio hoặc chạy lệnh tại thư mục gốc:
```bash
./gradlew :tzlookup:assembleRelease
```
File thư viện đầu ra nằm tại `tzlookup/build/outputs/aar/tzlookup-release.aar`. Copy file `.aar` này vào `app/libs/` của project khác và khai báo thêm `implementation("org.tukaani:xz:1.10")` + `implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")`.

## 2. Hoặc dùng qua JitPack / MavenLocal
- Chạy `./gradlew :tzlookup:publishToMavenLocal` để dùng ngay ở máy local.
- Hoặc push project này lên GitHub, tag một phiên bản (ví dụ `v1.0.0`) và import qua JitPack.

## 3. Tự động pull dữ liệu mới & build bản release mới
```bash
pip install shapely
python3 scripts/update_and_build.py
```
Script sẽ tự động kiểm tra bản phát hành mới nhất từ `evansiroky/timezone-boundary-builder`, tải về và cập nhật `tzlookup/src/main/assets/timezone.tzx` (kèm workflow `.github/workflows/build-release.yml` tự động build `.aar` trên GitHub Actions).
