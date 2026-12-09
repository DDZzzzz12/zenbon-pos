-- Release-marker migration for v1.3.0.
--
-- `changelog_release` (created in V79) is the single source of truth for the user-facing
-- release notes (CLAUDE.md rule 13). Write-only by design. Highlights are a curated subset:
-- operator-visible changes only, grouped under `## ` section headings (see V90 and
-- `ChangelogSection`). Scope: everything since v1.2.4 (dev merge 0e2772baa) - the server moved
-- from Exposed to SQLDelight with SQLite as a test/demo engine, Flyway V139-V142, the backup
-- manifest, the schema-drift report and the fiscal robustness fixes, plus the release-QA
-- fixes of rt77 (TSE queue retry/cancel, statistics trends, occupied tables, localized texts) and
-- invoice creation with long country names (V143). The auditor detail is in
-- tse-dokumentation.html, section "Naechste Version", which becomes v1.3.0 at the tag. The till
-- client changed (Geldtransit form, table push).
--
-- release_date MUST match the date of the git tag on `master` (set to 2026-12-10 for the tag);
-- correct it if the tag moves to another day. Validate an edit twice: an SQL-quoting walk ('' is one escaped
-- quote) AND a JSON parse of every array with equal en/de/zh item counts. Both engines seed it at
-- boot (BootSeeds; on SQLite through ReleaseMarkerSql). After the tag, late findings go in the
-- NEXT marker, never here.

INSERT INTO changelog_release (
    release_version,
    release_date,
    title_en, title_de, title_zh,
    summary_en, summary_de, summary_zh,
    highlights_en, highlights_de, highlights_zh,
    known_issues_en, known_issues_de, known_issues_zh
) VALUES (
    '1.3.0',
    '2026-12-10',

    'Checked backups and restores, schema check at start, more robust TSE signing',
    'Geprüfte Sicherungen und Wiederherstellungen, Schemaprüfung beim Start, robustere TSE-Signierung',
    '经校验的备份与恢复、启动时的数据库结构检查、更可靠的 TSE 签名',

    'The server has a new database layer. Backups now carry a check list that every restore verifies, and the server reports at start where the database differs from the delivery state. Several rare cases in which a receipt could stay unsigned, be signed twice or miss the Z-Bon are fixed. Upgraded installations are aligned with a fresh installation; the update stops and changes nothing if existing data breaks one of the new rules.',
    'Der Server hat eine neue Datenbankschicht. Sicherungen enthalten jetzt eine Prüfliste, die jede Wiederherstellung kontrolliert, und der Server meldet beim Start, wo die Datenbank vom Auslieferungsstand abweicht. Mehrere seltene Fälle, in denen ein Beleg unsigniert bleiben, doppelt signiert werden oder im Z-Bon fehlen konnte, sind behoben. Aktualisierte Installationen werden an eine Neuinstallation angeglichen; verstoßen vorhandene Daten gegen eine der neuen Regeln, bricht das Update ab und ändert nichts.',
    '服务器采用了新的数据库层。备份现在附带一份校验清单，每次恢复都会据此核对；服务器启动时会报告数据库与出厂状态的差异。修复了若干罕见情况：凭证可能未签名、被重复签名或未计入 Z-Bon。升级后的安装会与全新安装保持一致；如果现有数据违反新规则，更新会中止且不做任何更改。',

    '[
"## New",
"Backup check list. Every backup now records its database version and, per table, the row count and the sum of every money column. A restore checks the archive against it: a damaged backup is refused before anything changes, and if the loaded data does not match, the whole restore is rolled back. A backup made by a newer program version is refused.",
"Schema check at start. After every start the server compares the database with the delivery state and reports differences in the log and on the health page (Schema drift: N). It no longer changes the schema itself.",
"SQLite for test and demo. With DATABASE_ENGINE=sqlite the server runs on a single SQLite file instead of PostgreSQL. A file from database version 142 on is upgraded at start in one step that either completes or changes nothing, after saving a copy of the old state next to the file as <file>.pre-v<version>. PostgreSQL stays the default; nothing changes for existing installations.",
"## Changed",
"Database of upgraded installations. It is aligned with a fresh installation: unique rules, foreign keys, and only six data checks kept.",
"Z-Bon file names and tip payouts. A Z-Bon PDF is saved under its Z-Bon number, and the Kassenbuch text of a tip payout after a closing names the Z-Bon number instead of an internal id.",
"Table search. The typed text is matched literally: upper and lower case count, and the exact hit comes first.",
"## Fixed",
"Safe saving on power loss. The built-in PostgreSQL database now writes every booking to disk before it confirms it. Before, a power cut or an operating-system crash (not a crash of the program) shortly after a booking could lose the last bookings, including ones the TSE had already signed, and in rare cases damage the database.",
"TSE signing. A receipt, Storno, payment-method change, order or voucher sale whose request was interrupted now always keeps its signature link, so it is never left pending and signed a second time. A live signing whose TSE answer is lost is recorded in the audit log.",
"Late signing. An attempt that never reached the TSE (for example while it is unplugged) no longer uses up a retry. A late signing that finally fails is shown as failed instead of pending; a manual retry clears it.",
"Z-Bon and DSFinV-K. A Kassenbuch booking saved just before a closing is no longer missed by that closing. The DSFinV-K export reads one consistent state of the data in a fixed row order.",
"Kassenbuch receipt numbers. A number can no longer occur twice in the same cash book, the monthly series continues past 9999 instead of repeating, and an Eigenbeleg always carries the number of its own entry.",
"DATEV exports. Exports of outgoing invoices (AR ledger) and Buchungsstapel with receipts failed on installations upgraded from older versions because an outdated check rejected the log entry. They work again.",
"Backup time. A backup started in the back office now records its time the same way as the scheduled backup. On a server whose clock runs in UTC, the back office no longer shows it hours before its own copy on the backup drive.",
"Restore. A restore keeps a backup folder: if the archive has none, the installation folder or <data folder>/backups is used, so the next restore is not refused. A refused restore writes no safety backup, a safety backup never overwrites an earlier one, and it is taken whenever the shop holds business data, not only orders.",
"Geldtransit on the till. The form shows and checks the cash the Ladenkasse really holds, including cash sales not yet closed by a Z-Bon. It no longer refuses an amount the server accepts.",
"VAT rates. A rate used by bills or closings can no longer be deleted; the back office disables Delete and explains why, instead of showing a server error.",
"Tables on the till. A table freed on another device no longer keeps showing its last employee.",
"Employee numbers. The suggested next number ignores the shared device account, so creating a second employee no longer fails on a duplicate number.",
"Scheduled jobs. A job with an invalid stored schedule no longer stays marked as running and blocks later runs until a restart.",
"PDF files. A generated PDF never overwrites an existing file with the same name.",
"TSE signing queue in the back office. Retry and Cancel work again and show a translated result; before, every successful retry or cancel was shown as an error. A retry while no TSE answers is refused and changes nothing, and the cleanup keeps failed entries until they are retried or cancelled.",
"Statistics. The daily and hourly trends add up to the revenue shown in the headline.",
"Tables in the back office. Delete is no longer offered for an occupied table; a refused delete is explained in German.",
"Signing till. If the till designated for signing is deactivated, the back office still shows it, marked as no longer available, instead of None.",
"Vouchers. After vouchers are switched on, the voucher payment type appears on the tills without signing in again.",
"Order station sign-in. A manager sign-in that extends on activity now also extends while a dialog such as Storno or a table transfer is open.",
"Problem reports. A report sent to the public issue tracker no longer contains the server''s operating system and Java version.",
"Browser stations. The start page can no longer be set to the browser till for one browser while browser stations are switched off.",
"Texts. Remaining English texts in the German interface are translated, the printed Z-Bon names the country in German, amounts in error messages are shown with two decimals, and a new employee''s password is hidden while it is typed.",
"Opening hours. A second exception for the same date is refused with a message.",
"Audit log. Table transfers and tip payouts record their details as structured data instead of internal program text.",
"Invoices. Creating an invoice from a bill no longer fails when the shop or buyer country is written out in full, such as Deutschland. Buyer fields are limited to the length an invoice can store, and an e-invoice with an over-long free-text field is read instead of rejected."
]'::jsonb,
    '[
"## Neu",
"Prüfliste für Sicherungen. Jede Sicherung hält jetzt ihre Datenbankversion fest und je Tabelle die Zeilenzahl und die Summe jeder Geldspalte. Eine Wiederherstellung prüft das Archiv dagegen: Eine beschädigte Sicherung wird abgelehnt, bevor sich etwas ändert, und stimmen die geladenen Daten nicht, wird die ganze Wiederherstellung zurückgenommen. Eine Sicherung einer neueren Programmversion wird abgelehnt.",
"Schemaprüfung beim Start. Nach jedem Start vergleicht der Server die Datenbank mit dem Auslieferungsstand und meldet Abweichungen im Protokoll und auf der Health-Seite (Schema drift: N). Er ändert das Schema nicht mehr selbst.",
"SQLite für Test und Demo. Mit DATABASE_ENGINE=sqlite läuft der Server auf einer einzelnen SQLite-Datei statt auf PostgreSQL. Eine Datei ab Datenbankversion 142 wird beim Start in einem Zug aktualisiert, der entweder vollständig gelingt oder nichts ändert; vorher legt der Server eine Kopie des alten Stands als <Datei>.pre-v<Version> neben die Datei. PostgreSQL bleibt der Standard; für bestehende Installationen ändert sich nichts.",
"## Geändert",
"Datenbank aktualisierter Installationen. Sie wird an eine Neuinstallation angeglichen: Eindeutigkeitsregeln, Fremdschlüssel und nur noch sechs Datenprüfungen.",
"Z-Bon-Dateinamen und Trinkgeld-Auszahlungen. Ein Z-Bon-PDF wird unter seiner Z-Bon-Nummer gespeichert, und der Kassenbuch-Text einer Trinkgeld-Auszahlung nach einem Abschluss nennt die Z-Bon-Nummer statt einer internen Kennung.",
"Tischsuche. Der eingegebene Text wird wörtlich gesucht: Groß- und Kleinschreibung zählen, der genaue Treffer steht vorn.",
"## Korrigiert",
"Sicheres Speichern bei Stromausfall. Die mitgelieferte PostgreSQL-Datenbank schreibt jede Buchung jetzt auf die Festplatte, bevor sie sie bestätigt. Bisher konnten bei einem Stromausfall oder Absturz des Betriebssystems (nicht des Programms) kurz nach einer Buchung die letzten Buchungen verloren gehen, auch bereits von der TSE signierte, und in seltenen Fällen die Datenbank beschädigt werden.",
"TSE-Signierung. Ein Beleg, Storno, Zahlartwechsel, eine Bestellung oder ein Gutscheinverkauf, dessen Anfrage unterbrochen wurde, behält jetzt immer seine Signaturverknüpfung und bleibt deshalb nie ausstehend und wird nie ein zweites Mal signiert. Eine Live-Signierung, deren TSE-Antwort verloren geht, wird im Prüfprotokoll festgehalten.",
"Nachsignierung. Ein Versuch, der die TSE nie erreicht hat (etwa weil sie abgezogen ist), verbraucht keine Wiederholung mehr. Eine Nachsignierung, die endgültig fehlschlägt, wird als fehlgeschlagen statt als ausstehend angezeigt; ein manueller neuer Versuch hebt das auf.",
"Z-Bon und DSFinV-K. Eine Kassenbuch-Buchung, die kurz vor einem Abschluss gespeichert wurde, fehlt diesem Abschluss nicht mehr. Der DSFinV-K-Export liest einen einheitlichen Datenstand in fester Zeilenreihenfolge.",
"Kassenbuch-Belegnummern. Eine Nummer kann in derselben Kasse nicht mehr doppelt vorkommen, die Monatsserie läuft über 9999 hinaus weiter statt sich zu wiederholen, und ein Eigenbeleg trägt immer die Nummer seines eigenen Eintrags.",
"DATEV-Exporte. Exporte der Ausgangsrechnungen (AR-Journal) und Buchungsstapel mit Belegen schlugen auf aus älteren Versionen aktualisierten Installationen fehl, weil eine veraltete Prüfung den Protokolleintrag abwies. Sie funktionieren wieder.",
"Sicherungszeit. Eine im Backoffice gestartete Sicherung speichert ihre Uhrzeit jetzt genauso wie die geplante Sicherung. Auf einem Server mit UTC-Uhrzeit zeigt das Backoffice sie nicht mehr Stunden vor ihrer eigenen Kopie auf dem Sicherungsdatenträger an.",
"Wiederherstellung. Eine Wiederherstellung behält einen Sicherungsordner: Hat das Archiv keinen, gilt der Ordner der Installation oder <Programmdatenordner>/backups, sodass die nächste Wiederherstellung nicht abgelehnt wird. Eine abgelehnte Wiederherstellung schreibt keine Sicherheitskopie, eine Sicherheitskopie überschreibt nie eine frühere, und sie wird angelegt, sobald Geschäftsdaten vorhanden sind, nicht nur Bestellungen.",
"Geldtransit an der Kasse. Das Formular zeigt und prüft das Bargeld, das die Ladenkasse wirklich hält, einschließlich der Barumsätze, die noch kein Z-Bon abgeschlossen hat. Es lehnt keinen Betrag mehr ab, den der Server annimmt.",
"Mehrwertsteuersätze. Ein Satz, den Rechnungen oder Abschlüsse verwenden, lässt sich nicht mehr löschen; das Backoffice sperrt Löschen und nennt den Grund, statt einen Serverfehler zu zeigen.",
"Tische an der Kasse. Ein auf einem anderen Gerät freigegebener Tisch zeigt nicht mehr seinen letzten Mitarbeiter an.",
"Mitarbeiternummern. Die vorgeschlagene nächste Nummer übergeht das gemeinsame Gerätekonto, sodass das Anlegen eines zweiten Mitarbeiters nicht mehr an einer doppelten Nummer scheitert.",
"Geplante Aufgaben. Eine Aufgabe mit ungültigem gespeichertem Zeitplan bleibt nicht mehr als laufend markiert und blockiert bis zum Neustart keine späteren Läufe.",
"PDF-Dateien. Ein erzeugtes PDF überschreibt nie eine vorhandene Datei gleichen Namens.",
"TSE-Signierwarteschlange im Backoffice. Wiederholen und Abbrechen funktionieren wieder und zeigen ein übersetztes Ergebnis; bisher wurde jeder erfolgreiche Versuch als Fehler angezeigt. Ein neuer Versuch, während keine TSE antwortet, wird abgelehnt und ändert nichts, und die Bereinigung behält fehlgeschlagene Einträge, bis sie wiederholt oder abgebrochen werden.",
"Statistik. Die Tages- und Stundenverläufe ergeben in der Summe den oben angezeigten Umsatz.",
"Tische im Backoffice. Für einen besetzten Tisch wird Löschen nicht mehr angeboten; ein abgelehntes Löschen wird auf Deutsch erklärt.",
"Signierkasse. Ist die zum Signieren bestimmte Kasse deaktiviert, zeigt das Backoffice sie weiterhin an, als nicht mehr verfügbar markiert, statt Keine.",
"Gutscheine. Nach dem Einschalten der Gutscheine erscheint die Zahlart Gutschein an den Kassen ohne erneute Anmeldung.",
"Anmeldung an der Bestellstation. Eine Manager-Anmeldung, die sich bei Aktivität verlängert, verlängert sich jetzt auch, solange ein Dialog wie Storno oder Tischumzug offen ist.",
"Problemberichte. Ein Bericht an den öffentlichen Issue-Tracker enthält nicht mehr Betriebssystem und Java-Version des Servers.",
"Browser-Stationen. Die Startseite eines Browsers lässt sich nicht mehr auf die Browser-Kasse stellen, solange Browser-Stationen ausgeschaltet sind.",
"Texte. Verbliebene englische Texte in der deutschen Oberfläche sind übersetzt, der gedruckte Z-Bon nennt das Land auf Deutsch, Beträge in Fehlermeldungen erscheinen mit zwei Nachkommastellen, und das Passwort eines neuen Mitarbeiters ist bei der Eingabe verdeckt.",
"Öffnungszeiten. Eine zweite Ausnahme für dasselbe Datum wird mit einer Meldung abgelehnt.",
"Prüfprotokoll. Tischumzüge und Trinkgeld-Auszahlungen halten ihre Einzelheiten als strukturierte Daten fest statt als internen Programmtext.",
"Rechnungen. Eine Rechnung aus einem Beleg lässt sich auch dann erstellen, wenn das Land des Betriebs oder des Kunden ausgeschrieben ist, etwa Deutschland; bisher brach das Erstellen mit einem Fehler ab. Die Kundenfelder sind auf die speicherbare Länge begrenzt, und eine E-Rechnung mit einem überlangen Freitext wird eingelesen statt abgelehnt."
]'::jsonb,
    '[
"## 新增",
"备份校验清单。每份备份现在都会记录其数据库版本，以及每张表的行数和每个金额列的合计。恢复时会据此核对归档：损坏的备份会在任何更改之前被拒绝；如果加载后的数据不一致，整个恢复会被撤销。由更新版本程序创建的备份会被拒绝。",
"启动时的数据库结构检查。每次启动后，服务器会将数据库与出厂状态比较，并在日志和健康页面（Schema drift: N）报告差异。服务器不再自行修改数据库结构。",
"用于测试和演示的 SQLite。设置 DATABASE_ENGINE=sqlite 后，服务器使用单个 SQLite 文件代替 PostgreSQL。数据库版本 142 及以后的文件会在启动时一步升级，要么完整成功，要么不做任何更改；升级前服务器会把旧状态复制到文件旁，命名为 <文件>.pre-v<版本>。PostgreSQL 仍是默认选项，现有安装不受影响。",
"## 已更改",
"升级后安装的数据库。与全新安装保持一致：唯一性规则、外键，仅保留六项数据校验。",
"Z-Bon 文件名与小费发放。Z-Bon PDF 以其 Z-Bon 编号保存；日结后小费发放的现金账文字注明 Z-Bon 编号，而不是内部 ID。",
"桌台搜索。按输入的文字原样匹配：区分大小写，完全匹配的结果排在最前。",
"## 已修复",
"断电时的安全保存。内置的 PostgreSQL 数据库现在会先把每笔记账写入磁盘，然后才予以确认。此前，如果记账后不久发生断电或操作系统崩溃（而非程序崩溃），最后几笔记账可能丢失，包括 TSE 已签名的记账，少数情况下数据库还可能损坏。",
"TSE 签名。凭证、冲销、更改支付方式、订单或代金券销售的请求被中断时，现在始终保留其签名关联，因此不会停留在待处理状态，也不会被第二次签名。实时签名中 TSE 应答丢失的情况会记录在审计日志中。",
"迟延签名。从未到达 TSE 的尝试（例如 TSE 被拔出时）不再消耗重试次数。最终失败的迟延签名显示为失败而不是待处理；手动重试可清除该状态。",
"Z-Bon 与 DSFinV-K。日结前刚保存的现金账记录不再被该日结遗漏。DSFinV-K 导出读取一致的数据状态，并按固定的行顺序输出。",
"现金账凭证号。同一现金账簿中的凭证号不再可能重复，月度编号超过 9999 后继续递增而不再重复，自制凭证始终带有其所属记录的编号。",
"DATEV 导出。从旧版本升级的安装上，应收发票（AR 台账）导出以及带凭证的 Buchungsstapel 导出会失败，原因是一条过时的校验拒绝写入日志记录。现已恢复正常。",
"备份时间。在后台启动的备份现在与计划备份以相同方式记录时间。在时钟使用 UTC 的服务器上，后台不再将其显示为比备份介质上的副本早几个小时。",
"恢复。恢复后保留备份文件夹：如果归档中没有，则使用本安装的文件夹或 <程序数据文件夹>/backups，因此下一次恢复不会被拒绝。被拒绝的恢复不会写入安全备份，安全备份绝不覆盖较早的备份，并且只要存在业务数据（不仅是订单）就会创建。",
"收银端的现金转移（Geldtransit）。表单显示并校验 Ladenkasse 实际持有的现金，包括尚未被 Z-Bon 结算的现金销售。不再拒绝服务器会接受的金额。",
"增值税税率。已被账单或日结使用的税率不能再删除；后台会禁用删除并说明原因，而不是显示服务器错误。",
"收银端的桌台。在其他设备上释放的桌台不再显示其最后的员工。",
"员工编号。建议的下一个编号会忽略共享设备账户，因此创建第二名员工时不再因编号重复而失败。",
"计划任务。存储的计划无效的任务不再一直标记为运行中，也不再在重启前阻塞后续运行。",
"PDF 文件。生成的 PDF 绝不会覆盖同名的现有文件。",
"后台的 TSE 签名队列。重试和取消已恢复正常，并显示翻译后的结果；此前每次成功的重试或取消都会显示为错误。在没有 TSE 应答时重试会被拒绝且不做任何更改；清理会保留失败的条目，直到其被重试或取消。",
"统计。每日和每小时趋势的合计与标题中显示的营业额一致。",
"后台的桌台。被占用的桌台不再提供删除；被拒绝的删除会以德语说明原因。",
"签名收银台。如果指定用于签名的收银台被停用，后台仍会显示该收银台并标记为不再可用，而不是显示“无”。",
"代金券。启用代金券后，代金券支付方式会出现在收银台上，无需重新登录。",
"点单站登录。随操作自动延长的经理登录，现在在冲销或转台等对话框打开时也会延长。",
"问题报告。发送到公开问题跟踪器的报告不再包含服务器的操作系统和 Java 版本。",
"浏览器工作站。在浏览器工作站关闭期间，无法再将某个浏览器的起始页设为浏览器收银端。",
"文字。德语界面中残留的英文文字已翻译，打印的 Z-Bon 以德语显示国家名称，错误信息中的金额显示两位小数，新员工的密码在输入时被隐藏。",
"营业时间。同一日期的第二个例外会被拒绝并给出提示。",
"审计日志。转台和小费发放以结构化数据记录详情，而不是内部程序文本。",
"发票。店铺或买方的国家以全称填写（例如 Deutschland）时，也能从账单创建发票；此前创建会因错误而中断。买方字段限制为发票可保存的长度，含有超长自由文本的电子发票会被读取，而不再被拒绝。"
]'::jsonb,
    '[
"The update stops at start and changes nothing if existing data breaks one of the new rules: a Kassenbuch receipt number used twice in one cash book, or rows that violate a unique rule, a foreign key or a kept check. The message lists the rows; contact support and do not renumber or delete by hand. The next start runs the update again.",
"A database that has tables but no update history and differs from the delivery state is refused at start with one message.",
"SQLite (DATABASE_ENGINE=sqlite) is for test and demo only; do not use it for a real shop. A file from before database version 142, or one written by a newer program version, is refused and left unchanged. The server also refuses to start an empty database of one engine next to existing data of the other. A backup restores only into the same database version.",
"Re-exporting DSFinV-K for an earlier period can now name a TSE transaction that was started but never finished, with an explanation, where the older export showed none. The details for auditors are in the TSE documentation under Changes per version.",
"Reinstalling with a new, empty database cannot take over a TSE that is already commissioned: the TSE stays disabled and nothing is signed. Restore a backup instead; it carries the TSE settings.",
"There is no guided procedure yet for replacing a TSE that is full, defective or expiring. Contact support before a replacement; the individual steps (closing, full TSE export, decommissioning, registering the tills again, notice to the tax office) are described in the manual."
]'::jsonb,
    '[
"Das Update bricht beim Start ab und ändert nichts, wenn vorhandene Daten gegen eine der neuen Regeln verstoßen: eine Kassenbuch-Belegnummer, die in einer Kasse doppelt vorkommt, oder Zeilen, die eine Eindeutigkeitsregel, einen Fremdschlüssel oder eine beibehaltene Prüfung verletzen. Die Meldung nennt die Zeilen; bitte den Support kontaktieren und nicht von Hand umnummerieren oder löschen. Der nächste Start führt das Update erneut aus.",
"Eine Datenbank mit Tabellen, ohne Update-Verlauf und mit Abweichungen vom Auslieferungsstand wird beim Start mit einer Meldung abgelehnt.",
"SQLite (DATABASE_ENGINE=sqlite) ist nur für Test und Demo gedacht; nicht für ein echtes Geschäft verwenden. Eine Datei aus der Zeit vor Datenbankversion 142 oder von einer neueren Programmversion wird abgelehnt und bleibt unverändert. Der Server startet außerdem keine leere Datenbank der einen Art neben vorhandenen Daten der anderen. Eine Sicherung lässt sich nur in dieselbe Datenbankversion zurückspielen.",
"Ein erneuter DSFinV-K-Export für einen früheren Zeitraum kann jetzt eine TSE-Transaktion nennen, die gestartet, aber nie abgeschlossen wurde, samt Erklärung, wo der ältere Export keine zeigte. Die Einzelheiten für Prüfer stehen in der TSE-Dokumentation unter Änderungen je Version.",
"Eine Neuinstallation mit leerer Datenbank kann eine bereits in Betrieb genommene TSE nicht übernehmen: Die TSE bleibt deaktiviert, und es wird nichts signiert. Stattdessen eine Sicherung wiederherstellen; sie enthält die TSE-Einstellungen.",
"Für den Tausch einer vollen, defekten oder ablaufenden TSE gibt es noch kein geführtes Verfahren. Vor einem Tausch den Support kontaktieren; die einzelnen Schritte (Abschluss, vollständiger TSE-Export, Außerbetriebnahme, erneute Registrierung der Kassen, Meldung an das Finanzamt) sind im Handbuch beschrieben."
]'::jsonb,
    '[
"如果现有数据违反新规则，更新会在启动时中止且不做任何更改：同一现金账簿中凭证号重复，或有行违反唯一性规则、外键或保留的校验。提示信息会列出相关行；请联系支持人员，不要手动重新编号或删除。下次启动会再次执行更新。",
"已有数据表、没有更新历史且与出厂状态存在差异的数据库，启动时会被拒绝并给出一条提示。",
"SQLite（DATABASE_ENGINE=sqlite）仅供测试和演示，请勿用于真实商店。数据库版本 142 之前的文件或由更新版本程序写入的文件会被拒绝且保持不变。服务器也不会在另一种数据库已有数据的情况下启动一个空数据库。备份只能恢复到相同的数据库版本。",
"重新导出较早期间的 DSFinV-K 时，现在可能会列出一笔已开始但从未完成的 TSE 交易并附说明，而较早的导出中没有。面向审计人员的详细说明见 TSE 文档的“各版本的变更”。",
"使用全新的空数据库重新安装时，无法接管已投入使用的 TSE：TSE 保持停用，不会签名任何内容。请改为恢复备份，备份中包含 TSE 设置。",
"更换已满、故障或即将到期的 TSE 目前还没有引导流程。更换前请联系支持人员；各个步骤（日结、完整 TSE 导出、停用、重新注册收银台、向税务局报告）在手册中有说明。"
]'::jsonb
);
