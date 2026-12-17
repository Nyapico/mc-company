# DomCompany

国籍（町・国）を問わない会社システム。Paper / Purpur 1.21.8、Java 21。Vault 必須、PlaceholderAPI 任意。貸付の申し出には mailbox 1.3.0 以上が必要。
3台（hub / Main / Sigen）に同じ jar を入れ、共有 MySQL を正本にする。各台はプレースホルダ用の写ししか持たない。
queue には入れない。


## できること

| 段 | 中身 |
|---|---|
| 1 | 会社（個人事業 10万／株式会社 50万）・5階級と権限・重大操作の24時間猶予・失踪対策・会社口座と台帳・維持費・会社レベル・業種（1社1業種）・通知・官報・処分 |
| 2 | 会社倉庫（ページごとの権限・同時に1人）・給与（日／週／月・プレイ時間の下限）・賞与・買い取り（歩合給）・会社ショップ（小売業）・会社チャット |
| 3 | 株（名簿・譲渡制限つきの相対取引・配当・新株発行・分割・自己株式）・株主総会・親会社と子会社・課徴金・役員の欠格・差し止め |
| 4 | 取引所（上場・板・値幅・手数料・公募）・TOB・決算・大量保有・金融業（預金・利息・貸付・信用記録）・依頼掲示板・上場廃止・売却命令 |

| 5 | 不動産業（Towny の区画を、持ち主はそのままで信託で貸す・家賃の自動引き落とし・滞納で退去・名義人の自動移し替え） |
| 7 | 求人掲示板（募集 → 応募 → 受けるとその場で入社）・ショップの文字での売買（`/shop <タグ> list` / `buy`） |
| 6 | 会社どうしの発注・支払いの受け取り待ち・古い記録の掃除・運営への通知（Discord）・サブ垢の見張り・放置はプレイ時間に数えない・`/company law` |

作っていないもの: 会社名義のオークション出品（domauction 側の改修が要る）・合併・金融業による上場の仲介・官報の HP 掲載（`domcompany_news` を HP から読めば出せる）。

## ビルド

```bash
bash build.sh        # dist/domcompany-<version>.jar
```

paper-api と Vault は `../NationSystem/libs/`、PlaceholderAPI は `~/.gradle/caches` から拾う。
Towny（softdepend）は `libs/Towny-0.103.2.0.jar` を置いてビルドする（リポジトリには入れていない。`/opt/minecraft-c/plugins/` にある）。

## コマンド

`/company`（別名 `/kaisha`）。引数なしで GUI（倉庫・納品箱・ショップ・株へのボタンつき）。
`[タグ]` は複数の会社に入っているときだけ要る（`/company use <タグ>` で既定を選べる）。`-c` を付けると「会社として」操作する（役員のみ）。
各サブコマンドは `help` で詳しい使い方を出す。

| 分類 | コマンド |
|---|---|
| 会社 | `create <個人\|株式> <業種> <タグ> <社名>` → `confirm` / `info` `list` `news` `use` / `invite` `accept` `deny` `invites` `leave` `kick` / `rank` `ranks` `rankset` / `levelup` `type` `industry` |
| 重大操作 | `vice add\|remove` `transfer` `disband` / `pending` `cancel <番号>` |
| 口座 | `bank [deposit\|withdraw\|log [子会社のタグ]]` |
| 倉庫 | `vault [ページ]` `vault set <ページ> <name\|view\|put\|take> <値>` `vault log` `vault claim` |
| 給与 | `salary [set\|cycle\|minplay\|on\|off]` `bonus <all\|階級\|名前> <金額>` `payslip` |
| 買い取り | `buyback [add\|price\|quota\|remove]` `deliver` |
| ショップ | `shop add\|remove\|price` / `/shop <タグ>`（画面） / `/shop <タグ> list` / `/shop <タグ> buy <番号> [個数]`（文字で） |
| チャット | `/cc <発言>`（`/cc @タグ <発言>`） |
| 株 | `stock [<タグ>\|mine\|offers\|sell\|accept\|approve\|reject\|cancel\|dividend\|issue\|split\|retire]` |
| 総会 | `meeting [list\|propose <タグ> <議案>\|vote <番号> yes\|no]` |
| グループ | `group [タグ]` `subsidiary create <業種> <タグ> <社名> [社長]` `fund <タグ> <金額>` |
| 取引所 | `market [<タグ>\|buy\|sell\|orders\|cancel\|apply\|offering]` `tob [launch\|tender\|withdraw]` `report [タグ]` |
| 金融 | `deposit [banks\|<タグ> <金額>\|withdraw]` `bankrate <週%>` `loan [offer\|accept\|repay\|request\|requests\|reject\|cancel]` `credit [名前]` |
| 依頼 | `request [list\|mine\|new\|take\|done\|release\|approve\|cancel\|dispute]` |
| 不動産 | `estate [market\|mine\|list\|register\|rent\|unregister\|lease\|end\|info]` |
| 発注 | `order [list\|new <相手> <個数> <単価> [倉庫ページ]\|accept\|reject\|deliver\|cancel]` |
| 法律 | `law` |
| 求人 | `recruit [ページ]` `recruit post <一言>` `recruit close` `recruit apply <タグ> [一言]` `recruit applicants` `recruit accept\|reject <番号>` `recruit cancel <タグ>` `recruit mine` |

`/companyadmin`（`domcompany.admin`）: `list` `info` `log` `warn` `suspend` `unsuspend` `rename` `dissolve` `balance`
`fine` `banofficer` `unbanofficer` `block` `listing approve|reject` `delist` `forcesell` `request` `alts` `washtrades` `selftest` `reload`。
処分はすべて `admin_log` に残り、閲覧以外は官報（`/company news`）に載る。

## 仕組みの要点

- **会社はお金を生まない**: 設立費の資本金以外・維持費・昇格費・変更費・取引所の手数料・課徴金は消滅
- **重大操作**（解散・社長交代・副社長の任免・大口出金・配当・増資・分割・会社による株の購入・子会社の設立・グループ送金など）は24時間後に実行。役員の誰でも取り消せる。上場会社は申請の瞬間に官報へ（適時開示）
- **失踪対策**: 社長が14日不在で社長代行、30日で交代（副社長 → 幹部 → 平社員の順・役員欠格の人は除く）
- **預金の保全**: 会社が自由に使えるのは「残高 − 預金残高 × 50%」。清算では預金者への返済が最優先、残りは株式会社なら株主へ株数で按分
- **倉庫**: 同じページは同時に1人（ロックは3台をまたぐ）。権限の無い向きの操作はクリックで止める。保存は rev 一致が条件で、失敗したら `plugins/DomCompany/vault-conflicts/` に中身を書き出す
- **買い取り・ショップ**: 品は isSimilar（PDC まで）で照合。ショップは看板・チェストを使わず GUI だけ
- **給与**: 下の階級から払い、社長・副社長は最後。未払いが3回続くと新規採用が止まる
- **株**: 名簿の合計は常に発行済株式数。売りに出している株・TOB に応募している株は名簿から抜いて注文側で預かる
- **取引所**: 注文はその日限り・値幅 ±30%・自己対当なし・役員は自社に猶予中の重大操作があるとき売買不可・1/3 超は TOB が必要・手数料 1%
- **親子会社**: 50% 超で子会社（自動判定）。子会社は親の株を持てない・持ち合い各 25% まで・孫まで・子会社数はレベルで決まる。同業種の子会社化は運営へ届出（官報）
- **不動産業**: 区画の持ち主は会社の役員（名義人）のまま、借り手を Towny の区画の信託（trust）に入れる。信託は町の住民でなくても効く
  （大使館区画でなくてよい）。名義人を NPC にしないのは、NPC の住民は区画税を払えず没収されるため。DB を正として、Towny のある台が
  1 分ごとに信託・名義を合わせる。信託を変えたら Towny の権限キャッシュを更新する（しないと古い権限が残る）。Towny が無い台では区画を触るコマンドを断る
- **お金は本人がいる台で動かす**: 人への支払いは、本人がこの台にいればその場で Vault に入れ、いなければ受け取り待ち（`domcompany_payouts`）に
  置いて、本人がいる台・ログインした台で渡す。家賃・返済の引き落としも、本人が別の台にいるあいだは行わない（`players.online_server`）。
  別の台にいる人の所持金を外から触ると、その台の Vault のキャッシュとぶつかるため。**`server-name` は台ごとに別の名前にすること**
- **倉庫の保存**: 出し入れから 0.5 秒で保存する（落ちたときの複製の余地を小さくする）
- **会社どうしの発注**: 発注した会社が代金を預け、受けた会社の社員が納品箱から納めると、品は発注した会社の倉庫へ、代金はその分だけ受けた会社へ。
  期限・取り消し・解散で残りの代金は戻る。大口は24時間の猶予
- **運営への通知**: `alerts.discord-webhook` を入れると、企業結合の届出・取り付け・貸し倒れ・揉め事・処分などを Discord に送る（1件を1台だけが送る）
- **サブ垢の見張り**: IP は鍵つきハッシュだけを持つ。`/companyadmin alts` で同じ IP の社員、`washtrades` で同じ IP どうしの売買を出す。上場の申請にも添える
- **放置**: `payroll.afk-minutes` 以上操作していない人は、給与の条件のプレイ時間に数えない
- **掃除**: 古い通知・倉庫の出し入れ・明細・約定・プレイ時間・終わった申し込みや注文を `retention.*` の日数で消す（台帳・官報・運営の記録・決算・株価は消さない）
- **独占禁止の監視**: 小売の売上（直近7日）の 50% 超を1グループが占めると `admin_log` に `RETAIL_DOMINANCE`

## 貸付（0.9.0）

法人の金融業の社長・副社長が申し出ます。利率は1回（指定した間隔）あたりの % です。

```text
/company loan offer <相手|company:タグ> <元本> <利率%> <間隔日> <回数|利息のみ> [保証人:名前] [担保:額]
/company loan offer 依頼:<番号> <利率%> [保証人:名前] [担保:額]
/company confirm <契約番号>
/company loan accept <番号> [-c]
/company loan repay <番号> [金額] [-c]
/company loan request <銀行タグ> <元本> <元利均等|利息のみ> <間隔日> [回数] [-c]
/company loan requests [タグ]
/company loan reject <依頼番号>
/company loan cancel <依頼番号>
/company loan list [-c]
/company credit [名前|company:タグ]
```

`request:`・`guarantor:`・`collateral:` も使えます。担保0は省略できます。
借り手（会社なら社長）と保証人の mailbox に契約書が届き、両者が期限内に同意すると成立します。
保証人なしなら借り手の同意だけで成立します。会社の借り手は社長・副社長が同意でき、契約番号から会社を特定するので `-c` は省略できます。
借り手の同意時に所持金または会社の自由資金から担保を預かり、成立時に銀行の自由資金から元本を出します。
銀行の資金不足では同意と担保を保持し、期限内に再び confirm できます。`stock.offer-hours`（既定48時間）で失効し、担保は返ります。
元本・返金は Payout の受け取り待ちへ、会社への支払いは口座へ入ります。契約書メールの保管期限は `finance.contract-mail-days`（30日）です。
**契約書を読んだかどうかにかかわらず、confirm をもって全条項に同意したものとみなします。** 引数なしの confirm は従来の操作確認です。

元利均等は1回あたりの返済額を切り上げて計算し、間隔ごとに自動引落しします。
利率上限は `利率 × 7 ÷ 間隔日 ≤ finance.loan-rate-max`（週5%）、最大回数は `finance.loan-max-weeks`（52回）です。
利息のみは期限なしで、間隔ごとに `残元本 × 利率` の利息（小数2桁切上げ）を引き落とします。
未払い利息は元本に加え、repay で元本全額を一括返済します。一部返済はできません。
利率上限は `利率 ÷ 間隔日 ≤ finance.interest-only-rate-max-per-day`（1日5%）です。
間隔は `finance.loan-interval-days-min`〜`max`（1〜30日）。完済時にも担保を返します。

`finance.loan-default-after`（3回）連続で引き落とせないと貸し倒れになり、残額を借金として保持します。
回収順は **担保→借り手の所持金→他の銀行の預金→受け取り待ち→借り手が社長の会社の自由資金→保証人の同じ範囲** です。
会社の借り手はその会社の自由資金から回収します。別の台にオンラインの人の所持金はその台で扱います。
預金は預入先銀行の実残高まで回収し、不足分は残債として残します。貸し手の銀行自身の会社資金は循環回収しません。
回収は定期処理と借り手・保証人のログイン時に再試行し、関係者への通知・台帳・運営記録に残します。
借り手または保証人として残債がある本人は、会社の設立・加入ができません。
本人の残債、または同じ回線の別アカウントが借り手の残債を持つ場合、新しい借入依頼・申し出の相手・保証人になれません。
同じ回線というだけで既存の借金を肩代わりさせることはありません。申し出側には件数だけを警告します。

借入依頼は同じ銀行への OPEN が1件、全体で `finance.request-max-open`（3件）まで、`finance.request-days`（7日）で失効します。
その銀行から借り手への申し出後は ANSWERED と契約番号を記録します。銀行役員の requests には返済履歴の要約と同じ回線の件数が出ます。
借り手の cancel で取り下げ、銀行役員の reject で拒否できます。

## 3台から同時に触っても壊れない理由

- 書き込みは1トランザクションで、会社の行を `SELECT ... FOR UPDATE` で押さえてから権限と状態を読み直す
- 分離レベルは READ COMMITTED（MariaDB 11.6 以降の REPEATABLE READ はエラー 1020 になる）。デッドロック・ロック待ち・1020 は5回まで自動でやり直す
- 定期処理（`sweep-interval-minutes`）は3台とも走るが、対象の行を押さえて状態を見直すので同じものは1回しか実行されない。リーダー選出はしない
- Vault はメインスレッド。人へのお金は DB で会社から引いたあと Vault で入れ、入らなければ会社へ戻す

## 表（接頭辞 `domcompany_`）

第1段: companies / members / players / rank_settings / ledger / withdraw_daily / pending_actions / invites / notices / news / admin_log。
第2段以降: `storage/Schema.java` の TABLES。companies に足した列は起動時に information_schema を見て ALTER する。
時刻はエポックミリ秒、金額は DECIMAL(20,2)。列名に `rank` は使わない（MySQL 8 の予約語）。

## プレースホルダ

`%domcompany_name%` `%domcompany_tag%` `%domcompany_rank%` `%domcompany_type%` `%domcompany_industry%`
`%domcompany_level%` `%domcompany_count%`（操作対象の会社。所属なしは空文字）

## 試験

`/companyadmin selftest` — 同じ DB に `domcompany_selftest_` の表を作って 32 項目（株無効時は27項目）を試し、最後に消す。結果はログにも `[selftest]` で出る。
本番と同じサービス一式（`Services`）で組み立てるので、清算の片づけや重大操作の実行先の登録漏れも拾える。

1〜8: 同時出金・保全・3社上限の同時加入・猶予の1回実行・失踪・維持費・1日上限・清算の1回実行 /
9 給与 / 10 買い取り / 11 株と配当と按分 / 12 株主総会 / 13 取引所の同時注文（株とお金の保存） / 14 TOB の按分 /
15 預金 / 16 貸付 / 18 親子会社 / 19 倉庫のロック /
21 受け取り待ち / 22 別の台にいる人からは引かない / 23 掃除 / 24 運営への通知 / 25 サブ垢 / 26 業種 / 27 土地。
28 貸付計算 / 29 同意と担保 / 30 利息のみ / 31 回収順と別の台 / 32 借金の制限 / 33 借入依頼 / 34 契約書を追加。
0.9.0 の実機 SelfTest、Vault・mailbox の実連携、MySQL 8.4 での再実行は別途必要です（旧版の試験結果は引き継ぎません）。
