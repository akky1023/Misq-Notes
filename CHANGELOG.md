# Changelog

## [0.12.0](https://github.com/akky1023/Misq-Notes/compare/v0.11.0...v0.12.0) (2026-12-24)


### 機能追加

* フォルダとノートの並び替えを分離しパンくずD&D移動とホールド遷移を追加 ([fe143aa](https://github.com/akky1023/Misq-Notes/commit/fe143aa49028f6214ad5136c79a6b679059f32ee))
* フォルダのドラッグ並び替えと親・子フォルダへのドロップ移動を実装 ([7b02f11](https://github.com/akky1023/Misq-Notes/commit/7b02f116f0bd6e468d7a63ce0881860b0cf9c3bf))
* 下線で印をつける機能を各ペンで切り替え可能にしデフォルトを蛍光ペンのみONに変更 ([63a9ac1](https://github.com/akky1023/Misq-Notes/commit/63a9ac1bdcbc97c20d17a6a72b7952f6f4729628))


### 修正

* root表示時もパンくずリストの戻るボタンをグレーアウトで常時表示しレイアウトずれを防止 ([0020e10](https://github.com/akky1023/Misq-Notes/commit/0020e1002982ec6fcc4801bfc926a704d55c5489))

## [0.11.0](https://github.com/akky1023/Misq-Notes/compare/v0.10.0...v0.11.0) (2026-12-22)


### 機能追加

* ノート一覧の2ペインリスト・コンパクト表示・フォルダ階層パンくずリストを追加し省スペース化 ([ab966dd](https://github.com/akky1023/Misq-Notes/commit/ab966dd0b814c79e4c2f290376f760fd0fb55a96))


### 修正

* ブラシヘッダー辞書化パック(V2)を含む編集セッション確定時のエラーを修正 ([d24eb44](https://github.com/akky1023/Misq-Notes/commit/d24eb44b19173c1fbcf77b39bcd410b14b9cb6ef))

## [0.10.0](https://github.com/akky1023/Misq-Notes/compare/v0.9.0...v0.10.0) (2026-12-21)


### 機能追加

* ノート一覧・設定画面・エディタ操作系UIのデザインを統一リファイン ([5bad5b9](https://github.com/akky1023/Misq-Notes/commit/5bad5b908f69ea456004389bababfe12d81f456e))
* ノート一覧グリッドの最大列数を縦画面・横画面ごとに設定できるようにする ([a8b87be](https://github.com/akky1023/Misq-Notes/commit/a8b87becfc738940470cf26a6e6906185ab56f47))
* ノート一覧の追加ボタン上にフォルダ追加ボタンを追加し長押し作成を廃止 ([8890f28](https://github.com/akky1023/Misq-Notes/commit/8890f282d0a539f3e80d3cea4238d579ac2f2cdd))
* 外部同期の古いレシート整理とパックのコンパクション・未参照回収を追加 ([9c8344c](https://github.com/akky1023/Misq-Notes/commit/9c8344c40c36e8faf318b962f4e9cb09480368b0))
* 選択アクションをコピーへ変更しカットアイコン修正と消しゴムによる一括削除に対応 ([6307a4d](https://github.com/akky1023/Misq-Notes/commit/6307a4d5dacfedb4ed95c67c010c8db75861d409))
* 長押しメニューのデザインと出現アニメーションを刷新し貼り付けを統合 ([5fe9eb2](https://github.com/akky1023/Misq-Notes/commit/5fe9eb20c28e3c12bfd1bd1496493514fb3b1e5f))


### 修正

* misq-v4受信の未着パック厳格検証とキャンセル時の中断対応を強化 ([3208090](https://github.com/akky1023/Misq-Notes/commit/3208090afdd8b5d91fa9167f81aed9995d1b5fe0))
* 削除後のUndoで再エンコード差異があってもセッション確定できるようにする ([40bc5f0](https://github.com/akky1023/Misq-Notes/commit/40bc5f0fcd7bdcf337cbd717b43414ee014a4073))
* 外部同期を分割パック形式(misq-v4)へ移行しExternalStorageProviderのOOMを防ぐ ([da72060](https://github.com/akky1023/Misq-Notes/commit/da72060ebfdbe1deb7d37cc6ff97fd915c853119))


### 性能改善

* Format 3のメタデータdeflate圧縮と筆跡パック内ブラシヘッダー辞書化を追加 ([0849ee0](https://github.com/akky1023/Misq-Notes/commit/0849ee0aafaaf291ce20ce0ad2835b033928ee7a))

## [0.9.0](https://github.com/akky1023/Misq-Notes/compare/v0.8.0...v0.9.0) (2026-12-17)


### 機能追加

* 単下線の認識時に星と同じフラッシュを表示する ([4c5189a](https://github.com/akky1023/Misq-Notes/commit/4c5189a83fcd28c23cc6ce24dd667823c4221a87))


### 修正

* 余白挿入の開始時にノート全体の読み込みを待たないようにする ([312434c](https://github.com/akky1023/Misq-Notes/commit/312434c40839c2645d026b0e02b563618ad056d0))
* 外部同期の一時失敗とノート終了時のnullエラーを防ぐ ([facb53c](https://github.com/akky1023/Misq-Notes/commit/facb53cf73a1e02576f5c442d5affa83d81ca7ae))

## [0.8.0](https://github.com/akky1023/Misq-Notes/compare/v0.7.1...v0.8.0) (2026-12-04)


### 機能追加

* bound notebook undo history ([c9a7af8](https://github.com/akky1023/Misq-Notes/commit/c9a7af85edf39ecc48deabb8b99620f53fd3ab55))
* sync notebook edits on close ([f391fcb](https://github.com/akky1023/Misq-Notes/commit/f391fcb582776aa3ac9c87c730dba014e75f46bd))
* ノート間で筆跡を切り取り・貼り付けできるようにする ([6ceaadd](https://github.com/akky1023/Misq-Notes/commit/6ceaadd2b3a5f0ba1b5c387fef590ff59a010e31))
* 単下線をノートプレビューの目印にする ([3bbc280](https://github.com/akky1023/Misq-Notes/commit/3bbc28092cffbf3a0eb2ff7072ac5d96a8f39638))


### 修正

* ノート全体プレビューを改善 ([955c80b](https://github.com/akky1023/Misq-Notes/commit/955c80be4cec1962807df24d2b276fef1f027add))
* 検証ファイルの読み込みを65バイトに制限する ([aa21cf3](https://github.com/akky1023/Misq-Notes/commit/aa21cf32380573cf98c8f4f430f9473a43a195dc))
* 長時間使用時のメモリ負荷を抑える ([bf716d6](https://github.com/akky1023/Misq-Notes/commit/bf716d6c63d4813ef43d5131176f0ebc47f12fde))


### 性能改善

* PDF出力でページに重なる筆跡だけを走査する ([547b493](https://github.com/akky1023/Misq-Notes/commit/547b49338d5e70cd7f6b5a3980c32e2b71f5e773))
* ノートを開くとき表示範囲の筆跡を優先する ([1e667f4](https://github.com/akky1023/Misq-Notes/commit/1e667f4a2caf836e4f67469382f1b680cb569270))
* ノート一覧と削除状態を一度に読み込む ([fc78101](https://github.com/akky1023/Misq-Notes/commit/fc7810141e5d13f50dd33325af03cbcbae0aad67))
* ノート下部の編集で一覧サムネイルを再利用する ([ec9510b](https://github.com/akky1023/Misq-Notes/commit/ec9510bc634abb57571609d827a09c81d6982052))
* ノート切替時も復元済みの筆跡を再利用する ([45b03cd](https://github.com/akky1023/Misq-Notes/commit/45b03cd04493ff948c257466910a7a4f4725a0f8))
* ノート初回表示で先頭の筆跡を先に描く ([226edff](https://github.com/akky1023/Misq-Notes/commit/226edffd4bf4e3129b7d217db1e21a49d2fbc675))
* ノート管理のディレクトリ同期をまとめる ([99c86a9](https://github.com/akky1023/Misq-Notes/commit/99c86a95b253b6aec4c1aa5015f8e3f01805b63e))
* パックの検証と筆跡復元を重ねる ([1ed5425](https://github.com/akky1023/Misq-Notes/commit/1ed5425a40d897a19e54663f462b9855db17577a))
* フォルダの検証と一覧表示を軽くする ([d08af2e](https://github.com/akky1023/Misq-Notes/commit/d08af2e3964158802b87f9ea29b369b9f6f48dcf))
* プレビュー描画から本体保存を切り離す ([2d5b694](https://github.com/akky1023/Misq-Notes/commit/2d5b6946e26c6d60f4648d9aeff59816ce78f38b))
* 一覧のサムネイルと復旧確認の重複読込みを省く ([85d7c59](https://github.com/akky1023/Misq-Notes/commit/85d7c5999ddf76337515220b83845b9a3b13cb83))
* 一覧の起動時に使わない描画準備を遅延する ([7c0c7eb](https://github.com/akky1023/Misq-Notes/commit/7c0c7eb8e53b5d0eb53f1a650d0f102374083a93))
* 依存関係の走査で同じ保存情報を再読込しない ([589cc59](https://github.com/akky1023/Misq-Notes/commit/589cc59a16d8ae9c2cbfe2ffd0d545dcb937396b))
* 保存対象の筆跡を変更IDから直接取得する ([c4067f0](https://github.com/akky1023/Misq-Notes/commit/c4067f08fb8a29d4ff791a16d9828131fb3bf1ac))
* 保存版が一致する描画タイルをディスクから再利用する ([b90929d](https://github.com/akky1023/Misq-Notes/commit/b90929dce3a2d385085fdf18d62152dcd3cc9aa2))
* 再オープン時に描画済みタイルを再利用する ([b8d2921](https://github.com/akky1023/Misq-Notes/commit/b8d29214d939e0da479e9126b88d352b10e2042e))
* 再オープン時に検証済みの筆跡を再利用する ([80ed735](https://github.com/akky1023/Misq-Notes/commit/80ed73557304d5b89c34fe62b49b34552af0fafa))
* 再描画で筆跡の形状を再利用する ([1145f48](https://github.com/akky1023/Misq-Notes/commit/1145f480bcdd20fee2228fe1576d711e82df3ae1))
* 再表示の範囲が重なる筆跡を再利用する ([8ed8afe](https://github.com/akky1023/Misq-Notes/commit/8ed8afed8e7fac9d1f27d3118d47d29f090ccc0a))
* 初回受信のディレクトリ同期をまとめる ([148b1bc](https://github.com/akky1023/Misq-Notes/commit/148b1bcae428a429d2e551f2a37e6fd3e56d1177))
* 初回描画の筆跡輪郭をタイルで再利用する ([1300cdf](https://github.com/akky1023/Misq-Notes/commit/1300cdff3ae65db0f97217180e1695a1f20e6275))
* 受信時に検証済みの履歴を再利用する ([245b626](https://github.com/akky1023/Misq-Notes/commit/245b626c4d5907047ef3af997f403ec071540e7c))
* 同じ設定の書き直しを省く ([2f2276f](https://github.com/akky1023/Misq-Notes/commit/2f2276f587ba4d7e93c2bf34d1bd4402a533ab6b))
* 同期で変更のないノートの保存を省く ([80ba2a0](https://github.com/akky1023/Misq-Notes/commit/80ba2a07687788bd714da9a514a6ca68f26b4241))
* 同期中のコミット照合結果を共有する ([1b42ab7](https://github.com/akky1023/Misq-Notes/commit/1b42ab7d01312a922bb67b19df14041d0c36ff96))
* 同期先選択時の送受信で一覧を共有する ([8e0ab16](https://github.com/akky1023/Misq-Notes/commit/8e0ab1666ac340b6e7bb4c6277bae48744b2dc68))
* 同期履歴の検証済み依存情報を再利用する ([79ac143](https://github.com/akky1023/Misq-Notes/commit/79ac143ac129c3f342ad7603b0d0247bbd5a3d6c))
* 同期設定をメモリ上で組み立てる ([a5f0e15](https://github.com/akky1023/Misq-Notes/commit/a5f0e15b30b73f82d6fca52fa9e7803fa1cc183f))
* 増分同期パックの記録形式を小さくする ([3ef84f5](https://github.com/akky1023/Misq-Notes/commit/3ef84f50b4ba12389e8bed2fd1605b9b1c6bcd37))
* 外部ファイルのハッシュ変換を軽くする ([b526f63](https://github.com/akky1023/Misq-Notes/commit/b526f631117a4c66956a4886686f8800f910a90d))
* 外部ファイル一覧のコピーを省く ([f1b8c37](https://github.com/akky1023/Misq-Notes/commit/f1b8c37d92203d5b9ba5380ed08af53f3c045fbe))
* 外部公開で確認可能な小規模履歴の全件照会を省く ([564bd07](https://github.com/akky1023/Misq-Notes/commit/564bd07e3b383781102a9d982f8e5cde59e3a30a))
* 外部同期で確認済みの依存関係を再利用する ([5d81e54](https://github.com/akky1023/Misq-Notes/commit/5d81e548b15ff2c778b10f5dd2ddb4f02a400055))
* 外部同期の履歴走査と読み取りを減らす ([442f635](https://github.com/akky1023/Misq-Notes/commit/442f635ae721238864888a42d63ef04d4957aa41))
* 外部同期の索引を追加分だけ更新する ([66165d9](https://github.com/akky1023/Misq-Notes/commit/66165d9e36af0f9a81bb88057ea4e72c2a2e9b43))
* 外部履歴の再確認で祖先の広告読込みを省く ([cd909eb](https://github.com/akky1023/Misq-Notes/commit/cd909eb3da7263631f114da238fbc5f4cbed24f4))
* 復元前に保存済みの筆跡を表示する ([bd72584](https://github.com/akky1023/Misq-Notes/commit/bd725843aea312662413a9f3e61c843a0b4f17d3))
* 投げ縄判定で離れた辺を走査しない ([7c24e19](https://github.com/akky1023/Misq-Notes/commit/7c24e19952c01a56b6e857630c10bc4b8326b834))
* 描画ビューの再生成でタイルを引き継ぐ ([4ff0402](https://github.com/akky1023/Misq-Notes/commit/4ff04026abf2737feba1934e2df2a3f68e030a30))
* 明示的な保存で自動保存の待ち時間を省く ([91c6b7c](https://github.com/akky1023/Misq-Notes/commit/91c6b7cbabe5aa6cbd06e10bc04685dba9c29a92))
* 星印判定で入力点のリスト化を省く ([7948d92](https://github.com/akky1023/Misq-Notes/commit/7948d92a28ce73f03ec5d90565bdd5c979611a8d))
* 書き出し用の筆跡復元を並列化する ([c67a8e0](https://github.com/akky1023/Misq-Notes/commit/c67a8e04fcd7f7a72cd257c50388de25b18c9b46))
* 消しゴムの初回に輪郭を読まず外れを判定する ([26ec87b](https://github.com/akky1023/Misq-Notes/commit/26ec87bf50a5d97a6ee71271acb5e4321057659e))
* 消しゴムの密な輪郭判定を絞り込む ([ed86b27](https://github.com/akky1023/Misq-Notes/commit/ed86b279542245f0b65183848b43d65f073a5ecf))
* 消しゴムの範囲にない筆跡の輪郭走査を省く ([a1d3b86](https://github.com/akky1023/Misq-Notes/commit/a1d3b869df512ad2dbd5501945a1df44313f73b1))
* 画面外の編集後に描画タイルを再利用する ([f6db309](https://github.com/akky1023/Misq-Notes/commit/f6db3096499ab60364a7f3788444826fe2c0bf61))
* 筆跡が同じノートの再表示で描画を再利用する ([162219f](https://github.com/akky1023/Misq-Notes/commit/162219ffd14c71230f500cd17735cb24c26191f4))
* 筆跡の座標変換で入力オブジェクトを再利用する ([84a3d8e](https://github.com/akky1023/Misq-Notes/commit/84a3d8ebf9bbc8a2abafa04ef5165e57c25fff3e))
* 筆跡復元時の圧縮データコピーを省く ([25d0c49](https://github.com/akky1023/Misq-Notes/commit/25d0c495b01e81863e5040c1eea602d9c3c4bec4))
* 編集後も本文が同じ筆跡を再利用する ([1d36d08](https://github.com/akky1023/Misq-Notes/commit/1d36d08ddb82e7530227efa40581947100ed472e))
* 表示範囲の周辺にある筆跡を並列に復元する ([dbcc3f6](https://github.com/akky1023/Misq-Notes/commit/dbcc3f6772a2372e0072940eab3547d1bf3d0dca))
* 起動中の空の一覧を組み立てない ([d137bf4](https://github.com/akky1023/Misq-Notes/commit/d137bf491a4f3989257819484b0d88416f6133e4))
* 追記保存で検証済みの筆跡ページを再利用する ([68b2ffb](https://github.com/akky1023/Misq-Notes/commit/68b2ffb7ac019c0d326c4b1842902a42bc65e500))
* 追記時に既存の描画タイルを再利用する ([548e6ee](https://github.com/akky1023/Misq-Notes/commit/548e6eed6848be6e7391c1be4e5e6ff2997ef91e))
* 部分読み込みで筆跡パックの索引を再利用する ([de1acb0](https://github.com/akky1023/Misq-Notes/commit/de1acb05a48f88414d4996561a5be866fdb23694))
* 長い筆跡の復元負荷を分散する ([744c7c5](https://github.com/akky1023/Misq-Notes/commit/744c7c52e97916bd36470c58f5e26b51efb76e5d))
* 高密度な初回描画の記録を並列化する ([17e5092](https://github.com/akky1023/Misq-Notes/commit/17e50923a98d3ae90498abb005d3a2f7cb31facc))
* 高密度な筆跡の復元を並列化する ([762a30e](https://github.com/akky1023/Misq-Notes/commit/762a30e441937af20dcdb161576a9af4a2c9e6ce))
* 高密度ノートの初回復元を並列化する ([b813b1f](https://github.com/akky1023/Misq-Notes/commit/b813b1ff7f9695258e2df1dd5e21589835dda735))
* 高密度ノートの初回描画をバックグラウンドで準備する ([e66a59c](https://github.com/akky1023/Misq-Notes/commit/e66a59cd9b58708b2ead329d5f96931d5dae155a))

## [0.7.1](https://github.com/akky1023/Misq-Notes/compare/v0.7.0...v0.7.1) (2026-11-19)


### 修正

* 外部同期の一覧取得でメモリが膨張する問題を修正 ([fccc4ee](https://github.com/akky1023/Misq-Notes/commit/fccc4ee6c66b80c9816f6774e546aa0f112a47ba))

## [0.7.0](https://github.com/akky1023/Misq-Notes/compare/v0.6.1...v0.7.0) (2026-11-13)


### 機能追加

* 一覧の操作を長押しメニューに変更 ([7974e69](https://github.com/akky1023/Misq-Notes/commit/7974e69590f37f514a47f3ae39d13d98e79c2ecc))


### 修正

* 緩やかな筆圧変化を補正から除外 ([3b9b8b3](https://github.com/akky1023/Misq-Notes/commit/3b9b8b3c7cde99991ded49ba3602025192b0fb35))


### 性能改善

* 先読み処理を軽く ([c5bb22a](https://github.com/akky1023/Misq-Notes/commit/c5bb22a2c9e71882a8fe366fc07b84f306c85bb9))
* 外部同期の検証を軽く ([f66851a](https://github.com/akky1023/Misq-Notes/commit/f66851a82e571f5efee4ef1d9ca54d0f8564b1e6))
* 自動保存も軽く ([b0e75f8](https://github.com/akky1023/Misq-Notes/commit/b0e75f8fe704495c496bb2abfbf747009cc0275c))

## [0.6.1](https://github.com/akky1023/Misq-Notes/compare/v0.6.0...v0.6.1) (2026-11-09)


### 性能改善

* 一覧表示を外部同期から分離 ([89a8f2d](https://github.com/akky1023/Misq-Notes/commit/89a8f2d02bc529b17cc995dd65292f8b0787f178))

## [0.6.0](https://github.com/akky1023/Misq-Notes/compare/v0.5.0...v0.6.0) (2026-11-07)


### 機能追加

* 直線描画機能 ([faa572c](https://github.com/akky1023/Misq-Notes/commit/faa572ccce0f5e06eac83ced1e195939a70d4ef7))


### 修正

* 旧方式のサポートを廃止 ([1f314ab](https://github.com/akky1023/Misq-Notes/commit/1f314abd691f2cc6f4aaddb31052a76c21e1fd56))
* 硬直を修正 ([4ce1322](https://github.com/akky1023/Misq-Notes/commit/4ce132226acb44deb3ade4b3f04c83c0a812db7d))
* 筆跡補正をリアルタイム化 ([2e22c58](https://github.com/akky1023/Misq-Notes/commit/2e22c58d02cbef3ed72735081b395eeb5f51fa01))


### 性能改善

* マージプレビューの配置を効率化 ([6ad43aa](https://github.com/akky1023/Misq-Notes/commit/6ad43aa8bce67afe10ec58bc1211297e7df22775))
* 発熱を軽減した ([fc246a4](https://github.com/akky1023/Misq-Notes/commit/fc246a4fe840392f67d9a00c06832d3d5d3456c1))
* 編集プレビューの配置を効率化 ([9e05793](https://github.com/akky1023/Misq-Notes/commit/9e05793f647949f84ac512d275092e86d254912a))

## [0.5.0](https://github.com/akky1023/Misq-Notes/compare/v0.4.0...v0.5.0) (2026-11-04)


### ⚠ BREAKING CHANGES

* 保存形式を変更

### 機能追加

* 保存形式を変更 ([9ace591](https://github.com/akky1023/Misq-Notes/commit/9ace5911fc66e6972984ce83691e752e87fb3a9c))


### 修正

* いらない保存処理をカット ([0cca87f](https://github.com/akky1023/Misq-Notes/commit/0cca87f30b44aebcbf10b46cc8eb6b66be9f637f))
* インデックスの自動整理を追加 ([ad089da](https://github.com/akky1023/Misq-Notes/commit/ad089da253862e78a471abe22b08d63a4ef68b71))
* スクロール・ピンチできない問題がでてきたので修正 ([0d6b655](https://github.com/akky1023/Misq-Notes/commit/0d6b655df22e68147043d6b8594e2d0f6420b98a))
* できるだけ読み込み時間を短くする工夫 ([de4f1cb](https://github.com/akky1023/Misq-Notes/commit/de4f1cb430dfaa2bf7ba4c0962a7c6c04abbb43b))
* パフォーマンスを大幅に改善 ([ec22682](https://github.com/akky1023/Misq-Notes/commit/ec22682e0ec501da9a880d45bf79f0b93b0e23f3))
* プレビュの動作を改善 ([b60acb5](https://github.com/akky1023/Misq-Notes/commit/b60acb57343abb5befb3248dbb7ece5f691a4eff))
* 保存・読み込み処理を高速化 ([4c5de9c](https://github.com/akky1023/Misq-Notes/commit/4c5de9cfc167fddfd2e281650b3b14d71c30b11a))
* 削除・マージできない問題 ([4add5f5](https://github.com/akky1023/Misq-Notes/commit/4add5f5f18f503312bc443de2eddca8fee52472a))
* 外部保存で待たされる問題を修正 ([48d0205](https://github.com/akky1023/Misq-Notes/commit/48d02056058b1df7781aa04a79aa44b7fd8be88a))
* 拡大縮小がもうちょっとスムーズになるかも ([f8c557f](https://github.com/akky1023/Misq-Notes/commit/f8c557fde9d86cced80f215021f11e1c6dd66124))
* 現在処理をスピナーの下に書くようにした ([e2baad6](https://github.com/akky1023/Misq-Notes/commit/e2baad662b959e064582b6ed647100066e6bc7ea))
* 筆跡端に小さなコブがつく問題を修正 ([32e64ae](https://github.com/akky1023/Misq-Notes/commit/32e64ae2f18cc5a8947c386ad7537fbd7511638b))


### 性能改善

* スクロール先の輪郭を継続して先読み ([8a3a61a](https://github.com/akky1023/Misq-Notes/commit/8a3a61ac1e836b25de5c5ee61bd6e75addc29f01))
* 内容不変時のプレビュー再生成を省略 ([02765e7](https://github.com/akky1023/Misq-Notes/commit/02765e7948e36d7081177ad6a4174a8b8d33974b))
* 周辺キャッシュの再集計を間引く ([d201720](https://github.com/akky1023/Misq-Notes/commit/d201720d1eaa90a1d95982c3eba8c232fa2ef703))
* 画面端の筆跡の描画結果を再利用 ([dabd2d4](https://github.com/akky1023/Misq-Notes/commit/dabd2d47529bfc7f5a391ecc5bbe7889e806dac1))
* 筆跡パックの読み取りをバッファ化 ([bdf813a](https://github.com/akky1023/Misq-Notes/commit/bdf813a3cacecd3f7bf9279b924642c0af74ebd5))
* 筆跡一覧のページ探索を削減 ([f17c5e9](https://github.com/akky1023/Misq-Notes/commit/f17c5e92d59e9273a810b781b9afd7f73aedb081))
* 表示候補検索の重複処理を削減 ([2408321](https://github.com/akky1023/Misq-Notes/commit/240832189291fd8329e0522f3171bc57c5449d3b))
* 表示用の輪郭生成をまとめて再利用 ([b621ba8](https://github.com/akky1023/Misq-Notes/commit/b621ba84e4109eda4e3a83420979feec0e410f1f))

## [0.4.0](https://github.com/akky1023/Misq-Notes/compare/v0.3.1...v0.4.0) (2026-11-02)


### 機能追加

* マージ機能の追加 ([1c5524d](https://github.com/akky1023/Misq-Notes/commit/1c5524d2cd40d2611596d3ab1931a1999d53944a))
* 外部保存をガチ外部保存に変更 ([8dee38f](https://github.com/akky1023/Misq-Notes/commit/8dee38fa0dd1481799810499e9486f609c2df6d3))


### 修正

* 外部ストレージに保存する際クラッシュする問題の修正 ([2eafc92](https://github.com/akky1023/Misq-Notes/commit/2eafc92cc1e5965fb7b8a848559ce6a58795f040))
* 筆跡の欠けができる問題を修正 ([bb45fb1](https://github.com/akky1023/Misq-Notes/commit/bb45fb1cd3a0958e4be9ac999ca2a70b88f7a596))

## [0.3.1](https://github.com/akky1023/Misq-Notes/compare/v0.3.0...v0.3.1) (2026-10-28)


### 修正

* ハンドルの位置・プレビュ画面の横幅を記憶する ([ff38688](https://github.com/akky1023/Misq-Notes/commit/ff386881922f3765af42b0cd377f45d2716dee6e))
* プレビュの開閉ボタン ([e1628e1](https://github.com/akky1023/Misq-Notes/commit/e1628e1211a8f69544cef39871b9602d5a28e5b9))
* プレビュ画面のスリム化 ([1d0ad93](https://github.com/akky1023/Misq-Notes/commit/1d0ad93e0c492a1f5725e9d916521f9cd53dbf2d))
* メモリ不足でクラッシュする問題 ([c06757a](https://github.com/akky1023/Misq-Notes/commit/c06757a254269eb6ec1cb00297139646044d686c))
* 星タブをボタンに変更 ([f0c1580](https://github.com/akky1023/Misq-Notes/commit/f0c15802e6c08eba047475004953883b8f0d3a99))
* 星ボタンのアニメーション ([1211faf](https://github.com/akky1023/Misq-Notes/commit/1211fafecd116e7b5de33977e23fd5dd7ed0bce0))

## [0.3.0](https://github.com/akky1023/Misq-Notes/compare/v0.2.0...v0.3.0) (2026-10-27)


### 機能追加

* preview of whole pages ([3e5ae60](https://github.com/akky1023/Misq-Notes/commit/3e5ae60302dd6cc4ee8e1522a2105cf33f2f8a57))
* star-mark 機能 ([32c871c](https://github.com/akky1023/Misq-Notes/commit/32c871cdb6d0f29fe01aee0f2ace0ddfb1c3fe4c))
* ファストスクロールバー ([d92526e](https://github.com/akky1023/Misq-Notes/commit/d92526e079f9eb601455439913f56ed262b4d31d))


### 修正

* ストロークキャッシュの選択UI ([fb47356](https://github.com/akky1023/Misq-Notes/commit/fb47356e748c17f2907e4d0ff9b90d0d9c1f8f69))

## [0.2.0](https://github.com/akky1023/Misq-Notes/compare/v0.1.3...v0.2.0) (2026-10-26)


### ⚠ BREAKING CHANGES

* 新保存形式

### 機能追加

* 新保存形式 ([42ac3d7](https://github.com/akky1023/Misq-Notes/commit/42ac3d7718e74424fbf1e33fca148aa1c7f3bc01))


### 修正

* ツールボックスのUI ([10045dd](https://github.com/akky1023/Misq-Notes/commit/10045dde1972ab681cd03e1ff01bf423a301d3cc))
* メディアインポート機能の強化 ([9966178](https://github.com/akky1023/Misq-Notes/commit/9966178144aff21c28063df452d9cd420fb0acb2))
