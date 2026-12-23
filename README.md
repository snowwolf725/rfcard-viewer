# RF Card Viewer

唯讀的 Qualcomm RF card CA 組合檢視工具（Android，root 自動偵測版）。

它做三件事，不做其他事：

1. 以 root 列出韌體分割區裡的全部 RF card 檔案並解析；
2. 透過 modem 的 RF 掃描結果（`/rfc/rffe_scan/rffe_scan.dat`）確認目前生效的卡；
3. 列出每張卡宣告的 CA 組合（LTE CA、EN-DC、NR-CA），可搜尋、點開看 variant 明細。

它**不會**修改任何卡片、不寫入 modem EFS、不重啟 modem。root helper
（`helper/viewer-helper.c`）只有讀取指令，且只允許讀 `/rfc/` 底下的檔案。

## 支援的卡片格式

- **現代卡** `rf_config_XXXX_0_0.mbn`（含 SM8975 的版本後綴）：ELF32 → MCFG segment →
  Large-EFS `*_res.dat` → zlib → schema-less protobuf，解析 LTE CA / EN-DC / NR-CA。
  若 modem EFS 有 override pair（`*_res.dat` + `*_cmn.dat`），目前生效卡改顯示 override 內容。
- **舊式 SM8650 卡** `modem_pr/so/<hwid>_0_0.mbn`：ELF32 shared object，經 dynamic symbol
  table 找 LTE、EN-DC（`lte_nr5g_combos_info_table`）與 NR-CA
  （`nr5g_combos_info_table`）陣列；5G 組合名稱含 DL bandwidth class 字母
  （如 `41A-3A+n78A`，UL class 在已驗證樣本中全為 0，故不顯示）。

沒有 root 時可用「匯入 .mbn」或匯入 FAT 格式 `modem.img`（解析
`image/modem_pr/` 底下的卡片）檢視檔案，但無法得知目前生效的卡。

## 注意

列出的是**卡片宣告的組合**，不等於實際連線會用的組合：modem 還會依 SIM、電信商政策、
NV 設定過濾，網路端也不一定排程這些組合。

## 建置

需要 JDK 17+、Android SDK（platform 37、build-tools 36/37）與 NDK（編譯 root helper）。

```sh
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=/path/to/ndk
./gradlew :app:assembleRelease
./gradlew :core:test
```

## 授權

GPL-3.0。RF card 格式與 DIAG/EFS 協定的理解來自
[RFCard Studio](https://github.com/jason5545/rfcard-studio) 與 Efira 等 GPL-3.0 專案的
公開逆向成果；本專案的程式碼為重新實作，並以相同授權釋出。
