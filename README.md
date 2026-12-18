# Muse 遙控手機 / Muse 遥控手机

讓 Muse 直接操控安卓手機的滑順版 App（雲上老兵手刻，clean-room 自研）。
无障碍服务本机直连，对外提供 MCP 接口（Streamable HTTP），经 Tailscale
内网连接，**全程不挂公网、不用电脑**：手机上的 Muse App 发口令，
它就在同一台手机上打开 App、点按、输入、查价格、查路线。

## 功能

- 讀屏（無障礙元素樹，文字+座標，非截圖回傳，省流量）/ 點按 / 輸入 /
  滑動 / 按鍵 / 啟動 App / 截圖（備用，長邊壓 1080 JPEG）
- MCP 工具：`phone_status` / `phone_observe` / `phone_screenshot` /
  `phone_apps` / `phone_launch` / `phone_tap` / `phone_type` /
  `phone_key` / `phone_swipe` / `phone_wait`
- 懸浮小圓點：操控時顯示「Muse 觀看中/操作中」，短點展開狀態與
  「停止操控」，隨時可停
- 前台服務保活，退到後台不被系統輕易殺掉

## 權限三層（首頁一步一步往上開）

1. **唯讀**：只能看，不能點
2. **操控**：能點能開 App，系統彈窗與下單要你批准（60 秒不答=拒絕）
3. **付款前全自動**：系統「想要打開應用程式」彈窗自動勾「總是允許」再
   打開、領券/下單自動走到付款頁停駐

**付款永遠硬停，沒有第 4 層**：最終付款按鈕（立即支付/確認付款等）
硬拒絕、支付密碼頁不點不輸，批准也不能越過。發送訊息/轉帳仍彈批准窗。

## 安全邊界

- Bearer 令牌鑒權，令牌在 App 內生成，不寫死在程式碼裡
- 服務只綁定 Tailscale 的 100.x 地址（不綁 0.0.0.0），同一局域網的
  其他裝置連不到；Tailscale 沒連上時每 5 秒重試等待
- 通訊是明文 HTTP，靠 Tailscale（WireGuard）隧道加密；**不要把端口
  轉發/暴露到公網，也不要在非 Tailscale 網絡裡使用**
- HTTP 防護：請求頭上限 16KB、請求體上限 1MB、拒絕 chunked、
  90 秒超時；type 文本上限 2000 字
- 鎖屏熄屏時不能幹活（無障礙服務的系統限制）

## 安裝

1. 從 Release 下載 `laobing-phone.apk`，傳到手機安裝
   （需允許「安裝未知應用」）
2. 手機裝 Tailscale 並登入，與 Muse 同一內網
   （台灣/香港已開放 Muse，可直連；未開放地區請自行確認網絡）
3. 打開 App，點「開啟無障礙服務」，在系統設定裡開啟本 App；
   再點「開啟懸浮窗」授權小圓點
4. App 首頁顯示連接地址（`http://100.x.x.x:7467/mcp`）與令牌，
   把這組地址+令牌配給 Muse 即可

## 構建

`./build.sh`（JDK 17 + Android SDK 34，手工 aapt2/javac/d8，無 Gradle）。
需要自備 `app/res/mipmap-*/ic_launcher.png` 圖標與簽名 keystore
（腳本首次運行自動生成 debug keystore，口令可用環境變量
`KEYSTORE_PASS` 覆蓋）。

## 授權

MIT
