package com.memgres.client;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.Test;

import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * db-log-4 全集的目录查询：答案对照真实 PostgreSQL 18.7。
 *
 * <p>库是空的（没有用户表），比的全是客户端连上之后立刻要问的系统目录行为：{@code version()}、
 * {@code current_database}/{@code current_schemas}、{@code pg_database}/{@code pg_roles}/
 * {@code pg_namespace} 列表、{@code pg_cast}、{@code pg_type}、索引/约束/触发器/规则的自省列、
 * ACL 与注释的联合查询。全部走扩展协议（PreparedStatement 绑定 {@code ?::oid} 参数）。</p>
 *
 * <p><b>期望值来源。</b>{@link #PG187} 是 2026-12-10 在
 * {@code jdbc:postgresql://127.0.0.1:5432/postgres}（{@code PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)}，
 * 角色 {@code postgres}）上按同一批 SQL、同一批参数真实执行后采集的结果：{@code ## 查询名} 起块，
 * 块内第一行是列名（{@code |} 分隔），其后是数据行；{@code ((empty))} 零行、
 * {@code ((nocols:N))} N 行但没有可比较的列、{@code ((error))} PG 报错。
 * 值里 {@code \|}、{@code \\}、{@code \n} 是转义，{@code \N} 是 SQL NULL；
 * OID/{@code xmin}/版本串一类不稳定列在采集时已剔除，与比对口径一致。</p>
 *
 * <p><b>为什么不再连库。</b>原来是 {@code main()} 驱动的对比打印，没有 pg 就只能人工看输出；
 * 现在期望值固化在类里，任何机器都能跑，{@link #KNOWN_GAPS} 记录采集时确认过、目前仍与 18.7
 * 不同的查询。这个集合只能缩短：出现新差异、或已知差距被修好，测试都会失败并要求更新清单。</p>
 *
 * <p>引擎由本类自己启动，端口交给系统分配，不需要事先手工起 memgres 或 PostgreSQL。</p>
 */
public class ClientDbLog4ComparePg187Test {

    /** 采集期望值时真实 PostgreSQL 的版本；改快照必须同步改这里。 */
    static final String PG_VERSION = "PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)";

    /** PG 18.7 的真实结果，按 {@code ## 查询名} 分块。 */
    private static final String PG187 = """
## Q02_version
((nocols:1))
## Q03_current_db_schemas
a|b
postgres|{public}
## Q04_current_all
current_database|current_schema|current_user
postgres|public|postgres
## Q05_startup_time
((nocols:1))
## Q06_pg_locks_txid
((empty))
## Q07_txid_current
((nocols:1))
## Q08_pg_database
name|description|is_template|allow_connections|owner
postgres|default administrative connection database|f|t|postgres
template1|default template for new databases|t|t|postgres
template0|unmodifiable empty database|t|f|postgres
proxy-db|\\N|f|t|postgres
tflhigh_capture|\\N|f|t|postgres
## Q09_show_datestyle
DateStyle
ISO, MDY
## Q10_timezone_names
name|is_dst
Etc/GMT|f
Pacific/Easter|t
Australia/Hobart|t
UYST|t
Europe/Helsinki|f
America/Argentina/Rio_Gallegos|f
ADT|t
GFT|f
America/Argentina/Tucuman|f
Etc/GMT-6|f
Africa/Niamey|f
Asia/Seoul|f
Africa/Windhoek|f
Asia/Manila|f
Europe/London|f
Europe/Bratislava|f
EASST|t
Asia/Kashgar|f
America/Antigua|f
America/Regina|f
America/Campo_Grande|f
IST|f
BDT|f
MDT|t
Africa/Juba|f
NUT|f
America/Porto_Velho|f
America/Fort_Nelson|f
America/Curacao|f
America/Virgin|f
America/Argentina/San_Luis|f
Europe/San_Marino|f
PONT|f
Atlantic/Azores|f
GAMT|f
WET|f
Asia/Kuwait|f
Africa/Maputo|f
BRA|f
Etc/GMT+11|f
Asia/Samarkand|f
Asia/Irkutsk|f
ACWST|f
Africa/Kampala|f
WADT|t
EEST|t
MET|f
Asia/Shanghai|f
America/Yakutat|f
Asia/Jayapura|f
UCT|f
MUT|f
America/North_Dakota/New_Salem|f
TOT|f
Australia/Eucla|f
America/Creston|f
America/Glace_Bay|f
Africa/Nairobi|f
Africa/Cairo|f
Indian/Maldives|f
GMT|f
AZST|f
America/Cayenne|f
Asia/Bahrain|f
Europe/Belgrade|f
Asia/Aden|f
America/Winnipeg|f
Pacific/Auckland|t
BORT|f
Etc/GMT+0|f
America/Puerto_Rico|f
America/Grenada|f
Asia/Ashgabat|f
America/Chicago|f
BNT|f
MART|f
Pacific/Tarawa|f
AMT|f
America/Vancouver|f
America/Santiago|t
VET|f
CHUT|f
VUT|f
Antarctica/DumontDUrville|f
Pacific/Port_Moresby|f
Asia/Pontianak|f
America/Guadeloupe|f
NOVST|f
Antarctica/Casey|f
Asia/Yakutsk|f
Pacific/Nauru|f
Africa/Bujumbura|f
Europe/Warsaw|f
Asia/Dhaka|f
Pacific/Norfolk|t
Etc/GMT-14|f
GALT|f
Asia/Nicosia|f
OMSST|f
HST|f
Asia/Brunei|f
America/Paramaribo|f
Asia/Dushanbe|f
Europe/Budapest|f
Asia/Ho_Chi_Minh|f
Asia/Ulaanbaatar|f
America/Montserrat|f
Europe/Lisbon|f
Arctic/Longyearbyen|f
Asia/Magadan|f
EDT|t
America/Merida|f
MMT|f
PYST|t
Africa/Douala|f
Africa/Blantyre|f
MAWT|f
KGT|f
ARST|f
Asia/Muscat|f
Asia/Novokuznetsk|f
Pacific/Niue|f
America/Martinique|f
EAST|t
KRAST|f
America/Nassau|f
Africa/Addis_Ababa|f
Antarctica/Davis|f
America/Inuvik|f
Africa/Ouagadougou|f
Europe/Gibraltar|f
YEKT|f
MESZ|t
PWT|f
America/Sitka|f
OMST|f
Africa/Harare|f
Asia/Omsk|f
Europe/Astrakhan|f
Pacific/Rarotonga|f
Asia/Macau|f
BTT|f
Australia/Currie|t
Africa/Khartoum|f
Africa/Gaborone|f
America/Kralendijk|f
America/Moncton|f
Africa/Abidjan|f
NFT|f
Pacific/Fakaofo|f
Australia/Sydney|t
Europe/Samara|f
MEZ|f
PMST|f
America/Maceio|f
FKST|f
Etc/GMT-0|f
America/Halifax|f
TVT|f
America/Porto_Acre|f
Antarctica/Macquarie|t
Pacific/Majuro|f
MPT|f
Europe/Andorra|f
Africa/Libreville|f
EAT|f
Africa/Malabo|f
FKT|f
UZT|f
Asia/Jerusalem|f
GET|f
America/Chihuahua|f
Pacific/Johnston|f
Africa/Lome|f
Europe/Tirane|f
Asia/Phnom_Penh|f
BOT|f
Atlantic/Madeira|f
Europe/Nicosia|f
Europe/Amsterdam|f
KGST|t
America/Grand_Turk|f
PET|f
America/Manaus|f
Etc/GMT-5|f
America/Ojinaga|f
America/Indiana/Marengo|f
Pacific/Yap|f
America/Miquelon|f
Asia/Hovd|f
Asia/Kolkata|f
Africa/Nouakchott|f
Etc/GMT+12|f
XJT|f
Etc/GMT+5|f
EETDST|t
Asia/Anadyr|f
Australia/Yancowinna|t
AZOT|f
Etc/GMT-13|f
Europe/Vaduz|f
TFT|f
GYT|f
Australia/Brisbane|f
Etc/GMT+1|f
ART|f
America/Coral_Harbour|f
Pacific/Apia|f
America/Panama|f
America/St_Lucia|f
Etc/GMT-11|f
TMT|f
ICT|f
Europe/Sofia|f
America/Whitehorse|f
CXT|f
America/Santo_Domingo|f
America/Kentucky/Monticello|f
Asia/Bangkok|f
America/Yellowknife|f
America/Asuncion|f
America/Sao_Paulo|f
Europe/Malta|f
America/Indiana/Petersburg|f
Pacific/Tahiti|f
AEST|f
Asia/Srednekolymsk|f
IDT|t
Pacific/Guadalcanal|f
America/Guatemala|f
Africa/Brazzaville|f
Asia/Makassar|f
Etc/GMT+2|f
Asia/Ust-Nera|f
Europe/Ulyanovsk|f
America/Ensenada|f
Asia/Pyongyang|f
Etc/GMT-1|f
PDT|t
ANAT|f
Etc/GMT+6|f
America/Scoresbysund|f
Etc/GMT-3|f
Pacific/Tongatapu|f
America/Indiana/Indianapolis|f
Europe/Athens|f
PMDT|t
Asia/Kathmandu|f
PST|f
NPT|f
WDT|t
Asia/Dili|f
America/Thule|f
UTC|f
Asia/Bishkek|f
Pacific/Midway|f
Pacific/Funafuti|f
Indian/Cocos|f
America/Argentina/Ushuaia|f
Europe/Minsk|f
America/Atka|f
America/Cancun|f
Europe/Vatican|f
Antarctica/Syowa|f
Europe/Luxembourg|f
CET|f
Africa/Mbabane|f
America/Bahia_Banderas|f
Africa/Maseru|f
Asia/Yerevan|f
Pacific/Fiji|f
Asia/Vladivostok|f
PETT|f
ULAT|f
America/Denver|f
Etc/GMT-12|f
Europe/Ljubljana|f
Asia/Riyadh|f
Pacific/Noumea|f
Etc/GMT+9|f
ACDT|t
Etc/GMT-7|f
LHST|f
IRT|f
YAKT|f
Asia/Tashkent|f
Africa/Johannesburg|f
America/Jamaica|f
VOLT|f
DAVT|f
Asia/Amman|f
Europe/Kaliningrad|f
Africa/Asmara|f
ACT|f
LHDT|t
America/Tegucigalpa|f
America/Belem|f
NOVT|f
FJST|t
Europe/Vienna|f
Atlantic/Stanley|f
America/Lower_Princes|f
America/Dominica|f
Europe/Riga|f
America/Danmarkshavn|f
Asia/Sakhalin|f
America/Caracas|f
WETDST|t
Indian/Mahe|f
Asia/Taipei|f
America/Coyhaique|f
Africa/Porto-Novo|f
Asia/Tehran|f
JAYT|f
COT|f
Europe/Tallinn|f
Atlantic/Faroe|f
CST|f
America/Cuiaba|f
FNT|f
Indian/Mayotte|f
America/Indiana/Tell_City|f
Asia/Kuala_Lumpur|f
Atlantic/Cape_Verde|f
Africa/Ceuta|f
America/Metlakatla|f
Atlantic/Reykjavik|f
Australia/Broken_Hill|t
Asia/Kamchatka|f
Africa/Kigali|f
SADT|t
AKDT|t
Atlantic/South_Georgia|f
America/Barbados|f
Europe/Dublin|t
Factory|f
Asia/Krasnoyarsk|f
Asia/Novosibirsk|f
Asia/Aqtau|f
Antarctica/Rothera|f
MSD|t
Africa/Lubumbashi|f
Z|f
Australia/Lindeman|f
Etc/GMT+7|f
AESST|t
NST|f
Pacific/Kiritimati|f
America/Monterrey|f
Asia/Qyzylorda|f
America/Recife|f
Europe/Berlin|f
Asia/Yangon|f
America/Boa_Vista|f
CHADT|t
America/Indiana/Knox|f
America/Eirunepe|f
UYT|f
Etc/GMT-8|f
America/Noronha|f
Asia/Kuching|f
America/Juneau|f
Africa/Mogadishu|f
America/Cayman|f
AFT|f
Asia/Tokyo|f
Europe/Saratov|f
Europe/Tiraspol|f
Africa/El_Aaiun|f
CCT|f
WAT|f
Pacific/Guam|f
Asia/Baghdad|f
CLT|t
Atlantic/St_Helena|f
Indian/Antananarivo|f
BDST|t
AZT|f
America/Anguilla|f
America/Argentina/Mendoza|f
Etc/GMT-10|f
Africa/Conakry|f
America/Mazatlan|f
LINT|f
EGST|t
Etc/GMT+10|f
Europe/Zurich|f
Europe/Skopje|f
America/Cambridge_Bay|f
Asia/Istanbul|f
Antarctica/Troll|f
America/Adak|f
Pacific/Palau|f
KDT|t
Pacific/Galapagos|f
America/Havana|t
Europe/Madrid|f
Africa/Bamako|f
BST|t
AMST|f
MVT|f
America/Santa_Isabel|f
Europe/Moscow|f
Etc/GMT-4|f
Africa/Kinshasa|f
Asia/Oral|f
TKT|f
America/Managua|f
Pacific/Honolulu|f
Africa/Tripoli|f
Asia/Gaza|f
America/Santarem|f
MUST|t
METDST|t
America/Tijuana|f
Asia/Baku|f
Asia/Hebron|f
Pacific/Wake|f
Europe/Kirov|f
NDT|t
America/Argentina/Salta|f
CLST|t
Europe/Volgograd|f
Europe/Simferopol|f
America/St_Johns|f
Asia/Thimphu|f
ANAST|f
Africa/Dakar|f
CKT|f
America/Iqaluit|f
Pacific/Kosrae|f
America/North_Dakota/Center|f
Africa/Accra|f
America/Detroit|f
FJT|f
Indian/Kerguelen|f
Europe/Mariehamn|f
Africa/Lusaka|f
America/St_Barthelemy|f
America/Lima|f
America/Fortaleza|f
Africa/Ndjamena|f
America/Shiprock|f
America/Mexico_City|f
Etc/GMT+3|f
Pacific/Bougainville|f
America/New_York|f
TJT|f
CEST|t
Africa/Luanda|f
Etc/UCT|f
Asia/Damascus|f
Asia/Atyrau|f
America/Montreal|f
EGT|f
AKST|f
Europe/Busingen|f
Asia/Aqtobe|f
Europe/Prague|f
Europe/Isle_of_Man|f
Australia/Darwin|f
Atlantic/Bermuda|f
America/Aruba|f
IRKST|f
Indian/Christmas|f
Asia/Beirut|f
YAPT|f
Africa/Timbuktu|f
Asia/Vientiane|f
FET|f
America/Argentina/La_Rioja|f
AZOST|t
America/Argentina/Jujuy|f
PKST|t
Europe/Copenhagen|f
EST|f
CHAST|f
Africa/Bangui|f
America/Anchorage|f
America/Port_of_Spain|f
KST|f
Antarctica/Palmer|f
Asia/Tbilisi|f
TRUT|f
America/Nuuk|f
America/Pangnirtung|f
ACSST|t
Atlantic/Jan_Mayen|f
America/Indiana/Vevay|f
YEKST|t
VLAST|f
Europe/Belfast|f
Asia/Urumqi|f
Asia/Barnaul|f
America/Argentina/Cordoba|f
Asia/Khandyga|f
America/Resolute|f
Australia/Adelaide|t
AWST|f
Africa/Monrovia|f
Africa/Lagos|f
Europe/Oslo|f
localtime|f
Asia/Chita|f
America/Marigot|f
America/Thunder_Bay|f
Pacific/Pago_Pago|f
LKT|f
America/Bogota|f
Indian/Mauritius|f
America/Dawson_Creek|f
Antarctica/Vostok|f
America/Tortola|f
America/Guyana|f
CDT|t
LIGT|f
America/Los_Angeles|f
Australia/Lord_Howe|t
America/Ciudad_Juarez|f
America/Araguaina|f
Asia/Dubai|f
America/Dawson|f
CETDST|t
Europe/Guernsey|f
America/Nipigon|f
SGT|f
PHT|f
Etc/GMT0|f
Asia/Famagusta|f
IOT|f
SAST|f
Atlantic/Canary|f
Australia/Canberra|t
America/Bahia|f
America/Goose_Bay|f
Europe/Bucharest|f
Asia/Kabul|f
posixrules|f
Etc/Zulu|f
America/Toronto|f
BRT|f
PETST|f
FNST|t
MSK|f
Africa/Algiers|f
Asia/Almaty|f
Australia/Melbourne|t
Europe/Istanbul|f
America/Punta_Arenas|f
America/North_Dakota/Beulah|f
Etc/GMT-9|f
Pacific/Saipan|f
UT|f
AST|f
America/Rankin_Inlet|f
America/St_Vincent|f
SCT|f
America/Matamoros|f
Indian/Reunion|f
MYT|f
Asia/Yekaterinburg|f
Asia/Hong_Kong|f
America/Blanc-Sablon|f
KRAT|f
Europe/Brussels|f
Europe/Vilnius|f
Europe/Monaco|f
Pacific/Pohnpei|f
America/Argentina/Catamarca|f
Africa/Dar_es_Salaam|f
NZT|f
AEDT|t
Europe/Kyiv|f
ACST|f
Asia/Chongqing|f
Europe/Stockholm|f
America/Menominee|f
Europe/Sarajevo|f
Asia/Karachi|f
CADT|t
VLAT|f
NZDT|t
PGT|f
America/St_Kitts|f
Indian/Comoro|f
America/Edmonton|f
America/Phoenix|f
PYT|f
GEST|f
JST|f
Pacific/Samoa|f
Asia/Colombo|f
Europe/Chisinau|f
Europe/Jersey|f
Australia/Perth|f
Indian/Chagos|f
Africa/Casablanca|f
America/Guayaquil|f
TAHT|f
Pacific/Wallis|f
MHT|f
Europe/Zagreb|f
America/Kentucky/Louisville|f
America/Swift_Current|f
America/St_Thomas|f
America/Argentina/San_Juan|f
WFT|f
America/Port-au-Prince|f
CAST|f
GILT|f
Pacific/Chuuk|f
America/Hermosillo|f
AWSST|t
Africa/Banjul|f
IRKT|f
HKT|f
Africa/Freetown|f
America/Belize|f
Pacific/Kanton|f
Pacific/Chatham|t
Etc/Greenwich|f
America/Argentina/Buenos_Aires|f
RET|f
Asia/Qatar|f
Etc/GMT-2|f
Pacific/Efate|f
America/La_Paz|f
Asia/Tomsk|f
Antarctica/Mawson|f
Etc/UTC|f
Antarctica/McMurdo|t
MAGT|f
MEST|t
WAKT|f
ULAST|t
LMT|f
Etc/GMT+8|f
WGST|t
BRST|t
Africa/Bissau|f
America/Boise|f
Africa/Sao_Tome|f
Asia/Jakarta|f
America/Montevideo|f
Asia/Tel_Aviv|f
EET|f
Europe/Podgorica|f
America/Rainy_River|f
America/Indiana/Vincennes|f
Africa/Tunis|f
Asia/Harbin|f
America/El_Salvador|f
WGT|f
KOST|f
America/Rio_Branco|f
ALMT|f
ZULU|f
MST|f
America/Nome|f
Etc/GMT+4|f
Europe/Rome|f
America/Atikokan|f
WAST|f
Europe/Paris|f
Pacific/Pitcairn|f
Asia/Qostanay|f
MAGST|f
YAKST|f
Pacific/Kwajalein|f
Asia/Singapore|f
PKT|f
Africa/Djibouti|f
Pacific/Marquesas|f
DDUT|f
America/Costa_Rica|f
Etc/Universal|f
UZST|t
ALMST|t
NZST|f
America/Indiana/Winamac|f
Pacific/Gambier|f
## Q11_pg_roles
role_name|is_super|is_inherit|can_createrole|can_createdb|can_login|is_replication|conn_limit|valid_until|bypass_rls|config|description
pg_database_owner|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_all_data|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_write_all_data|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_monitor|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_all_settings|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_all_stats|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_stat_scan_tables|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_server_files|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_write_server_files|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_execute_server_program|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_signal_backend|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_checkpoint|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_maintain|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_use_reserved_connections|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_create_subscription|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_signal_autovacuum_worker|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
postgres|t|t|t|t|t|t|-1|\\N|t|\\N|\\N
ii_r3|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_m1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_p1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_p2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_c1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_c3|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_cl|f|t|f|f|t|f|5|\\N|f|\\N|\\N
r14_auth_ni|f|f|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_rep|f|t|f|f|f|t|-1|\\N|f|\\N|\\N
r14_auth_a1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_a2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_go1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_dp|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_hr1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_hr2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_rls_u1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_rls_u2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_rls_bp|f|t|f|f|f|f|-1|\\N|t|\\N|\\N
r14_rls_bp2|f|t|f|f|f|f|-1|\\N|t|\\N|\\N
r15_sa_r1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_r_reset|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_r_none|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_r_cr|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_rtg_r|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_grantor|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_grantee|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_lo_user|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_fs_u|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_set_u|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_adp_owner|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_adp_grantee|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_rc_a|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_rc_b|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_lolu|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_rv|f|t|f|f|f|f|-1|2099-01-01 08:00:00+08|f|\\N|\\N
r18_rc|f|t|f|f|f|f|5|\\N|f|\\N|\\N
r18_rf|f|t|f|f|f|f|-1|\\N|f|{work_mem=42MB}|\\N
r18_rb|f|t|f|f|f|f|-1|\\N|t|\\N|\\N
r18_nsrole|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_nsag|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_rlsu|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_hasr|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_rlsow|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
ig_dr|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
memgres|t|t|f|f|t|f|-1|\\N|f|\\N|\\N
## Q12_pg_auth_members
admin_option
f
f
f
f
f
f
f
t
f
## Q13_pg_tablespace
name|owner|location|options|comment
pg_default|postgres||\\N|\\N
pg_global|postgres||\\N|\\N
regress_tblspace|postgres|pg_tblspc/57493|\\N|\\N
## Q14_tablespace_db_acl
acl
\\N
\\N
\\N
\\N
{=c/postgres,postgres=CTc/postgres}
{=c/postgres,postgres=CTc/postgres}
\\N
\\N
## Q15_pg_namespace
name|description|owner
public|standard public schema|pg_database_owner
pg_catalog|system catalog schema|postgres
pg_toast|reserved schema for TOAST tables|postgres
information_schema|\\N|postgres
pg_temp_29|\\N|postgres
pg_toast_temp_29|\\N|postgres
## Q16_usesuper
usesuper
t
## Q17_pg_event_trigger
((empty))
## Q18_pg_fdw
((empty))
## Q19_pg_foreign_server
((empty))
## Q20_pg_user_mapping
((empty))
## Q21_pg_am
access_method_name|handler_name|access_method_type
heap|pg_catalog.heap_tableam_handler|t
btree|pg_catalog.bthandler|i
hash|pg_catalog.hashhandler|i
gist|pg_catalog.gisthandler|i
gin|pg_catalog.ginhandler|i
spgist|pg_catalog.spghandler|i
brin|pg_catalog.brinhandler|i
## Q22_pg_extension
name|schema_name|available_updates
plpgsql|pg_catalog|{}
## Q23_pg_language
name|trusted|handler|handlerschema|inline|inlineschema|validator|validatorschema
c|f|\\N|\\N|\\N|\\N|fmgr_c_validator|pg_catalog
internal|f|\\N|\\N|\\N|\\N|fmgr_internal_validator|pg_catalog
plpgsql|t|plpgsql_call_handler|pg_catalog|plpgsql_inline_handler|pg_catalog|plpgsql_validator|pg_catalog
sql|t|\\N|\\N|\\N|\\N|fmgr_sql_validator|pg_catalog
## Q24_desc_global
kind|description
A|heap table access method
A|b-tree index access method
A|hash index access method
A|GiST index access method
A|GIN index access method
A|SP-GiST index access method
A|block range index (BRIN) access method
L|built-in functions
L|dynamically-loaded C functions
L|SQL-language functions
E|PL/pgSQL procedural language
L|PL/pgSQL procedural language
## Q25_acl_global
acl
\\N
\\N
\\N
\\N
\\N
{postgres=UC/postgres,=U/postgres}
{pg_database_owner=UC/pg_database_owner,=U/pg_database_owner}
{postgres=UC/postgres,=U/postgres}
\\N
\\N
## Q26_pg_cast
castsource_name|casttarget_name|castfunc_name|castcontext|castmethod
pg_catalog.bool|pg_catalog.text|pg_catalog.text|a|f
pg_catalog.bool|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.bool|pg_catalog.bpchar|pg_catalog.text|a|f
pg_catalog.bool|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.bytea|pg_catalog.int8|pg_catalog.int8|e|f
pg_catalog.bytea|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.bytea|pg_catalog.int2|pg_catalog.int2|e|f
pg_catalog."char"|pg_catalog.bpchar|pg_catalog.bpchar|a|f
pg_catalog."char"|pg_catalog.text|pg_catalog.text|i|f
pg_catalog."char"|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog."char"|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.name|pg_catalog.text|pg_catalog.text|i|f
pg_catalog.name|pg_catalog.bpchar|pg_catalog.bpchar|a|f
pg_catalog.name|pg_catalog."varchar"|pg_catalog."varchar"|a|f
pg_catalog.int8|pg_catalog.regcollation|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog.int8|pg_catalog.regrole|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.bytea|pg_catalog.bytea|e|f
pg_catalog.int8|pg_catalog.regnamespace|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regdictionary|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regconfig|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regtype|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regclass|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regproc|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regoperator|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regoper|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regprocedure|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog.int8|pg_catalog."bit"|pg_catalog."bit"|e|f
pg_catalog.int8|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.int8|pg_catalog.money|pg_catalog.money|a|f
pg_catalog.int8|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.int8|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog.int8|pg_catalog.oid|pg_catalog.oid|i|f
pg_catalog.int2|pg_catalog.regclass|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regtype|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.oid|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regcollation|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regconfig|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regdictionary|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.bytea|pg_catalog.bytea|e|f
pg_catalog.int2|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.int2|pg_catalog.regnamespace|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regrole|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.int4|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog.int2|pg_catalog.regprocedure|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog.int2|pg_catalog.regproc|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regoper|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regoperator|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.int8|pg_catalog.int8|i|f
pg_catalog.int4|pg_catalog.bool|pg_catalog.bool|e|f
pg_catalog.int4|pg_catalog.bytea|pg_catalog.bytea|e|f
pg_catalog.int4|pg_catalog."char"|pg_catalog."char"|e|f
pg_catalog.int4|pg_catalog.int8|pg_catalog.int8|i|f
pg_catalog.int4|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.int4|pg_catalog.regproc|\\N|i|b
pg_catalog.int4|pg_catalog.oid|\\N|i|b
pg_catalog.int4|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog.int4|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.int4|pg_catalog.money|pg_catalog.money|a|f
pg_catalog.int4|pg_catalog."bit"|pg_catalog."bit"|e|f
pg_catalog.int4|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog.int4|pg_catalog.regprocedure|\\N|i|b
pg_catalog.int4|pg_catalog.regoper|\\N|i|b
pg_catalog.int4|pg_catalog.regoperator|\\N|i|b
pg_catalog.int4|pg_catalog.regclass|\\N|i|b
pg_catalog.int4|pg_catalog.regtype|\\N|i|b
pg_catalog.int4|pg_catalog.regconfig|\\N|i|b
pg_catalog.int4|pg_catalog.regdictionary|\\N|i|b
pg_catalog.int4|pg_catalog.regnamespace|\\N|i|b
pg_catalog.int4|pg_catalog.regrole|\\N|i|b
pg_catalog.int4|pg_catalog.regcollation|\\N|i|b
pg_catalog.regproc|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regproc|pg_catalog.regprocedure|\\N|i|b
pg_catalog.regproc|pg_catalog.oid|\\N|i|b
pg_catalog.regproc|pg_catalog.int4|\\N|a|b
pg_catalog.text|pg_catalog."char"|pg_catalog."char"|a|f
pg_catalog.text|pg_catalog.xml|pg_catalog.xml|e|f
pg_catalog.text|pg_catalog.regclass|pg_catalog.regclass|i|f
pg_catalog.text|pg_catalog.bpchar|\\N|i|b
pg_catalog.text|pg_catalog."varchar"|\\N|i|b
pg_catalog.text|pg_catalog.name|pg_catalog.name|i|f
pg_catalog.oid|pg_catalog.regtype|\\N|i|b
pg_catalog.oid|pg_catalog.regprocedure|\\N|i|b
pg_catalog.oid|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.oid|pg_catalog.regproc|\\N|i|b
pg_catalog.oid|pg_catalog.int4|\\N|a|b
pg_catalog.oid|pg_catalog.regoper|\\N|i|b
pg_catalog.oid|pg_catalog.regoperator|\\N|i|b
pg_catalog.oid|pg_catalog.regdictionary|\\N|i|b
pg_catalog.oid|pg_catalog.regnamespace|\\N|i|b
pg_catalog.oid|pg_catalog.regconfig|\\N|i|b
pg_catalog.oid|pg_catalog.regrole|\\N|i|b
pg_catalog.oid|pg_catalog.regcollation|\\N|i|b
pg_catalog.oid|pg_catalog.regclass|\\N|i|b
pg_catalog."json"|pg_catalog.jsonb|\\N|a|i
pg_catalog.xml|pg_catalog."varchar"|\\N|a|b
pg_catalog.xml|pg_catalog.bpchar|\\N|a|b
pg_catalog.xml|pg_catalog.text|\\N|a|b
pg_catalog.pg_node_tree|pg_catalog.text|\\N|i|b
pg_catalog.point|pg_catalog.box|pg_catalog.box|a|f
pg_catalog.lseg|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.path|pg_catalog.polygon|pg_catalog.polygon|a|f
pg_catalog.box|pg_catalog.circle|pg_catalog.circle|e|f
pg_catalog.box|pg_catalog.lseg|pg_catalog.lseg|e|f
pg_catalog.box|pg_catalog.polygon|pg_catalog.polygon|a|f
pg_catalog.box|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.polygon|pg_catalog.box|pg_catalog.box|e|f
pg_catalog.polygon|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.polygon|pg_catalog.path|pg_catalog.path|a|f
pg_catalog.polygon|pg_catalog.circle|pg_catalog.circle|e|f
pg_catalog.cidr|pg_catalog.bpchar|pg_catalog.text|a|f
pg_catalog.cidr|pg_catalog.inet|\\N|i|b
pg_catalog.cidr|pg_catalog.text|pg_catalog.text|a|f
pg_catalog.cidr|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.float4|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.float4|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.float4|pg_catalog."numeric"|pg_catalog."numeric"|a|f
pg_catalog.float4|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.float4|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog.float8|pg_catalog."numeric"|pg_catalog."numeric"|a|f
pg_catalog.float8|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.float8|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog.float8|pg_catalog.float4|pg_catalog.float4|a|f
pg_catalog.float8|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.circle|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.circle|pg_catalog.polygon|pg_catalog.polygon|e|f
pg_catalog.circle|pg_catalog.box|pg_catalog.box|e|f
pg_catalog.macaddr8|pg_catalog.macaddr|pg_catalog.macaddr|i|f
pg_catalog.money|pg_catalog."numeric"|pg_catalog."numeric"|a|f
pg_catalog.macaddr|pg_catalog.macaddr8|pg_catalog.macaddr8|i|f
pg_catalog.inet|pg_catalog.cidr|pg_catalog.cidr|a|f
pg_catalog.inet|pg_catalog.text|pg_catalog.text|a|f
pg_catalog.inet|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.inet|pg_catalog.bpchar|pg_catalog.text|a|f
pg_catalog.bpchar|pg_catalog.xml|pg_catalog.xml|e|f
pg_catalog.bpchar|pg_catalog.text|pg_catalog.text|i|f
pg_catalog.bpchar|pg_catalog."varchar"|pg_catalog.text|i|f
pg_catalog.bpchar|pg_catalog."char"|pg_catalog."char"|a|f
pg_catalog.bpchar|pg_catalog.bpchar|pg_catalog.bpchar|i|f
pg_catalog.bpchar|pg_catalog.name|pg_catalog.name|i|f
pg_catalog."varchar"|pg_catalog.name|pg_catalog.name|i|f
pg_catalog."varchar"|pg_catalog."char"|pg_catalog."char"|a|f
pg_catalog."varchar"|pg_catalog.xml|pg_catalog.xml|e|f
pg_catalog."varchar"|pg_catalog.regclass|pg_catalog.regclass|i|f
pg_catalog."varchar"|pg_catalog.bpchar|\\N|i|b
pg_catalog."varchar"|pg_catalog.text|\\N|i|b
pg_catalog."varchar"|pg_catalog."varchar"|pg_catalog."varchar"|i|f
pg_catalog.date|pg_catalog.timestamptz|pg_catalog.timestamptz|i|f
pg_catalog.date|pg_catalog."timestamp"|pg_catalog."timestamp"|i|f
pg_catalog."time"|pg_catalog.timetz|pg_catalog.timetz|i|f
pg_catalog."time"|pg_catalog."interval"|pg_catalog."interval"|i|f
pg_catalog."time"|pg_catalog."time"|pg_catalog."time"|i|f
pg_catalog."timestamp"|pg_catalog."timestamp"|pg_catalog."timestamp"|i|f
pg_catalog."timestamp"|pg_catalog.date|pg_catalog.date|a|f
pg_catalog."timestamp"|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog."timestamp"|pg_catalog.timestamptz|pg_catalog.timestamptz|i|f
pg_catalog.timestamptz|pg_catalog."timestamp"|pg_catalog."timestamp"|a|f
pg_catalog.timestamptz|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog.timestamptz|pg_catalog.date|pg_catalog.date|a|f
pg_catalog.timestamptz|pg_catalog.timestamptz|pg_catalog.timestamptz|i|f
pg_catalog.timestamptz|pg_catalog.timetz|pg_catalog.timetz|a|f
pg_catalog."interval"|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog."interval"|pg_catalog."interval"|pg_catalog."interval"|i|f
pg_catalog.timetz|pg_catalog.timetz|pg_catalog.timetz|i|f
pg_catalog.timetz|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog."bit"|pg_catalog.varbit|\\N|i|b
pg_catalog."bit"|pg_catalog.int8|pg_catalog.int8|e|f
pg_catalog."bit"|pg_catalog."bit"|pg_catalog."bit"|i|f
pg_catalog."bit"|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.varbit|pg_catalog."bit"|\\N|i|b
pg_catalog.varbit|pg_catalog.varbit|pg_catalog.varbit|i|f
pg_catalog."numeric"|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog."numeric"|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog."numeric"|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog."numeric"|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog."numeric"|pg_catalog.money|pg_catalog.money|a|f
pg_catalog."numeric"|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog."numeric"|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.regprocedure|pg_catalog.oid|\\N|i|b
pg_catalog.regprocedure|pg_catalog.int4|\\N|a|b
pg_catalog.regprocedure|pg_catalog.regproc|\\N|i|b
pg_catalog.regprocedure|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regoper|pg_catalog.regoperator|\\N|i|b
pg_catalog.regoper|pg_catalog.int4|\\N|a|b
pg_catalog.regoper|pg_catalog.oid|\\N|i|b
pg_catalog.regoper|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regoperator|pg_catalog.regoper|\\N|i|b
pg_catalog.regoperator|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regoperator|pg_catalog.int4|\\N|a|b
pg_catalog.regoperator|pg_catalog.oid|\\N|i|b
pg_catalog.regclass|pg_catalog.oid|\\N|i|b
pg_catalog.regclass|pg_catalog.int4|\\N|a|b
pg_catalog.regclass|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regtype|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regtype|pg_catalog.int4|\\N|a|b
pg_catalog.regtype|pg_catalog.oid|\\N|i|b
pg_catalog.pg_ndistinct|pg_catalog.text|\\N|i|i
pg_catalog.pg_ndistinct|pg_catalog.bytea|\\N|i|b
pg_catalog.pg_dependencies|pg_catalog.text|\\N|i|i
pg_catalog.pg_dependencies|pg_catalog.bytea|\\N|i|b
pg_catalog.regconfig|pg_catalog.oid|\\N|i|b
pg_catalog.regconfig|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regconfig|pg_catalog.int4|\\N|a|b
pg_catalog.regdictionary|pg_catalog.int4|\\N|a|b
pg_catalog.regdictionary|pg_catalog.oid|\\N|i|b
pg_catalog.regdictionary|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.jsonb|pg_catalog."json"|\\N|a|i
pg_catalog.jsonb|pg_catalog.int8|pg_catalog.int8|e|f
pg_catalog.jsonb|pg_catalog.float8|pg_catalog.float8|e|f
pg_catalog.jsonb|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.jsonb|pg_catalog.bool|pg_catalog.bool|e|f
pg_catalog.jsonb|pg_catalog.float4|pg_catalog.float4|e|f
pg_catalog.jsonb|pg_catalog."numeric"|pg_catalog."numeric"|e|f
pg_catalog.jsonb|pg_catalog.int2|pg_catalog.int2|e|f
pg_catalog.int4range|pg_catalog.int4multirange|pg_catalog.int4multirange|e|f
pg_catalog.numrange|pg_catalog.nummultirange|pg_catalog.nummultirange|e|f
pg_catalog.tsrange|pg_catalog.tsmultirange|pg_catalog.tsmultirange|e|f
pg_catalog.tstzrange|pg_catalog.tstzmultirange|pg_catalog.tstzmultirange|e|f
pg_catalog.daterange|pg_catalog.datemultirange|pg_catalog.datemultirange|e|f
pg_catalog.int8range|pg_catalog.int8multirange|pg_catalog.int8multirange|e|f
pg_catalog.regnamespace|pg_catalog.int4|\\N|a|b
pg_catalog.regnamespace|pg_catalog.oid|\\N|i|b
pg_catalog.regnamespace|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regrole|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regrole|pg_catalog.oid|\\N|i|b
pg_catalog.regrole|pg_catalog.int4|\\N|a|b
pg_catalog.regcollation|pg_catalog.oid|\\N|i|b
pg_catalog.regcollation|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regcollation|pg_catalog.int4|\\N|a|b
pg_catalog.pg_mcv_list|pg_catalog.text|\\N|i|i
pg_catalog.pg_mcv_list|pg_catalog.bytea|\\N|i|b
pg_catalog.xid8|pg_catalog.xid|pg_catalog.xid|e|f
## Q27_extension_depend
((nocols:4))
## Q28_big_union_oids
kind
r
r
r
T
T
## Q29_big_union_names
kind|name
r|rv_t
r|proxy_complex_crud_test
r|order_by_check
T|sync_pct
T|sync_color
## Q30_proc_args
((empty))
## Q31_column_names
kind|position|name
r|7|flag
r|12|blob
r|11|payload
r|10|tags
r|9|uid
r|8|created_at
r|1|id
r|2|name
r|3|price
r|4|ratio
r|5|qty
r|6|total
r|12|blob
r|6|total
r|7|flag
r|8|created_at
r|9|uid
r|10|tags
r|11|payload
r|1|id
r|2|name
r|3|price
r|4|ratio
r|5|qty
r|6|u
r|5|ts
r|4|name
r|3|v2
r|2|v
r|1|id
## Q32_sequence_listing
((empty))
## Q33_type_listing
type_name|type_sub_kind|type_category|type_def|dimensions_number|default_expression|mandatory|owner
sync_color|e|E|\\N|0|\\N|f|postgres
sync_pct|d|N|integer|0|0|f|postgres
## Q34_table_listing
table_kind|table_name|options|persistence|ancestors|successors|is_partition|partition_key|partition_expression|owner
r|proxy_complex_crud_test|\\N|p|\\N|\\N|f|\\N|\\N|postgres
r|order_by_check|\\N|p|\\N|\\N|f|\\N|\\N|postgres
r|rv_t|\\N|p|\\N|\\N|f|\\N|\\N|postgres
## Q35_foreign_table
((empty))
## Q36_schema_arg_types
((empty))
## Q37_routines
((empty))
## Q38_aggregates
((empty))
## Q39_operators
((empty))
## Q40_collation
((empty))
## Q41_opclass
((empty))
## Q42_opfamily
((empty))
## Q43_amop_oids
((empty))
## Q44_amop_details
((empty))
## Q45_amproc_oids
((empty))
## Q46_amproc_details
((empty))
## Q47_index_oids
indexrelid
197262
197246
202342
202344
## Q48_index_head
table_kind|index_name|is_unique|is_primary|nulls_not_distinct|condition|ancestors
r|order_by_check_pkey|t|t|f|\\N|\\N
r|proxy_complex_crud_test_pkey|t|t|f|\\N|\\N
r|rv_t_pkey|t|t|f|\\N|\\N
r|rv_t_v2_idx|f|f|f|\\N|\\N
## Q49_index_columns_KEY
col_idx|in_key|column_position|column_options|collation|collation_schema|collation_str|opclass|opclass_schema|opclass_str|expression|can_order
1|t|1|0|0|\\N|\\N|1978|\\N|\\N|\\N|t
1|t|1|0|0|\\N|\\N|1978|\\N|\\N|\\N|t
1|t|1|0|0|\\N|\\N|3124|\\N|\\N|\\N|t
1|t|3|0|0|\\N|\\N|3124|\\N|\\N|\\N|t
## Q50_constraint_oids
((nocols:7))
## Q51_constraint_details
table_kind|con_name|con_kind|con_columns|is_deferrable|is_init_deferred|on_update|on_delete|no_inherit|con_expression|ref_columns|excl_operators|excl_operators_str
r|order_by_check_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|rv_t_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|proxy_complex_crud_test_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
## Q52_rewrite_oids
((empty))
## Q53_policy_oids
((empty))
## Q54_policy_details
((empty))
## Q55_trigger_oids
((empty))
## Q56_desc_objects
((empty))
## Q57_desc_details
((empty))
## Q58_acl_with_xid
acl
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
## Q59_attr_acl
attr_position|acl
1|\\N
2|\\N
3|\\N
4|\\N
5|\\N
6|\\N
7|\\N
8|\\N
9|\\N
10|\\N
11|\\N
12|\\N
1|\\N
1|\\N
2|\\N
3|\\N
4|\\N
5|\\N
6|\\N
7|\\N
8|\\N
9|\\N
10|\\N
11|\\N
12|\\N
1|\\N
1|\\N
2|\\N
3|\\N
4|\\N
5|\\N
6|\\N
1|\\N
1|\\N
## Q60_depend_seq
((empty))
## Q61_viewdef
((empty))
## Q62_function_source
((empty))
## Q63_show_txn_iso
transaction_isolation
read committed
""";

    /** 与 PG 18.7 仍有差距的查询（采集时逐条确认），只能删除不能新增。 */
    private static final Set<String> KNOWN_GAPS = new TreeSet<>(List.of(
            "Q03_current_db_schemas",
            "Q04_current_all",
            "Q08_pg_database",
            "Q10_timezone_names",
            "Q11_pg_roles",
            "Q12_pg_auth_members",
            "Q13_pg_tablespace",
            "Q14_tablespace_db_acl",
            "Q15_pg_namespace",
            "Q24_desc_global",
            "Q25_acl_global",
            "Q26_pg_cast",
            "Q28_big_union_oids",
            "Q29_big_union_names",
            "Q31_column_names",
            "Q33_type_listing",
            "Q34_table_listing",
            "Q47_index_oids",
            "Q48_index_head",
            "Q49_index_columns_KEY",
            "Q50_constraint_oids",
            "Q51_constraint_details",
            "Q58_acl_with_xid",
            "Q59_attr_acl"
));

    /** 解析后的快照：查询名 → 期望结果。 */
    private static final Map<String, Expected> SNAPSHOT = parse(PG187);

    static int totalOk = 0;
    static int totalDiff = 0;
    static int totalMemErr = 0;
    static int totalBothErr = 0;
    static final List<String> okQueries = new ArrayList<>();
    static final List<String> diffQueries = new ArrayList<>();
    static final List<String> memErrQueries = new ArrayList<>();

    /** 一条查询在 PG 18.7 上的期望：列名、数据行，或 empty / nocols / error 三种标记。 */
    record Expected(List<String> columns, List<List<String>> rows, String marker) {
        boolean isEmpty() { return "empty".equals(marker); }
        boolean hasNoColumns() { return "nocols".equals(marker); }
        boolean isError() { return "error".equals(marker); }
    }

    @Test
    void runComparison() throws Exception {
        // Start Memgres (no preferQueryMode=simple, uses extended protocol)
        Memgres memgres = Memgres.builder().port(0).build().start();
        String memUrl = memgres.getJdbcUrl();
        Connection memConn = DriverManager.getConnection(memUrl, memgres.getUser(), "");
        memConn.setAutoCommit(true);

        // Connect to PG 18 (no preferQueryMode=simple)
        // NO user tables; database is empty. Only system catalog queries.

        // Get namespace OIDs for public schema
        int memNsOid = getOid(memConn, "SELECT oid FROM pg_namespace WHERE nspname = 'public'");
        // Get txid from each (for xid-parameterized queries)
        String memTxid = getStr(memConn, "select case when pg_catalog.pg_is_in_recovery() then null else (pg_catalog.txid_current() % 4294967296)::varchar::bigint end as current_txid");
        System.out.println("\n=== db-log-4.txt Query Comparison: Memgres vs PG 18 (Extended Protocol, Empty DB) ===\n");

        // =====================================================================
        // GLOBAL QUERIES (no parameters): queries 1-27 from db-log-4.txt
        // =====================================================================

        // Q2: select version()
        comparePs("Q02_version",
                "select version()",
                memConn, new Object[]{}, new Object[]{});

        // Q3: current_database/schemas
        comparePs("Q03_current_db_schemas",
                "select current_database() as a, current_schemas(false) as b",
                memConn, new Object[]{}, new Object[]{});

        // Q4: current_database/schema/user
        comparePs("Q04_current_all",
                "select current_database(), current_schema(), current_user",
                memConn, new Object[]{}, new Object[]{});

        // Q5: startup_time
        comparePs("Q05_startup_time",
                "select round(extract(epoch from pg_postmaster_start_time() at time zone 'UTC')) as startup_time",
                memConn, new Object[]{}, new Object[]{});

        // Q6: pg_locks transaction_id
        comparePs("Q06_pg_locks_txid",
                "select L.transactionid::varchar::bigint as transaction_id\n" +
                "from pg_catalog.pg_locks L\n" +
                "where L.transactionid is not null\n" +
                "order by pg_catalog.age(L.transactionid) desc\n" +
                "limit 1",
                memConn, new Object[]{}, new Object[]{});

        // Q7: txid_current
        comparePs("Q07_txid_current",
                "select case\n" +
                "  when pg_catalog.pg_is_in_recovery()\n" +
                "    then null\n" +
                "  else\n" +
                "    (pg_catalog.txid_current() % 4294967296)::varchar::bigint\n" +
                "  end as current_txid",
                memConn, new Object[]{}, new Object[]{});

        // Q8: pg_database listing
        comparePs("Q08_pg_database",
                "select N.oid::bigint as id,\n" +
                "       datname as name,\n" +
                "       D.description,\n" +
                "       datistemplate as is_template,\n" +
                "       datallowconn as allow_connections,\n" +
                "       pg_catalog.pg_get_userbyid(N.datdba) as \"owner\"\n" +
                "from pg_catalog.pg_database N\n" +
                "  left join pg_catalog.pg_shdescription D on N.oid = D.objoid\n" +
                "order by case when datname = pg_catalog.current_database() then -1::bigint else N.oid::bigint end",
                memConn, new Object[]{}, new Object[]{});

        // Q9: show DateStyle
        comparePs("Q09_show_datestyle",
                "show DateStyle",
                memConn, new Object[]{}, new Object[]{});

        // Q10: timezone_names union
        comparePs("Q10_timezone_names",
                "select name, is_dst from pg_catalog.pg_timezone_names\n" +
                "union distinct\n" +
                "select abbrev as name, is_dst from pg_catalog.pg_timezone_abbrevs",
                memConn, new Object[]{}, new Object[]{});

        // Q11: pg_roles listing
        comparePs("Q11_pg_roles",
                "select R.oid::bigint as role_id, rolname as role_name,\n" +
                "  rolsuper is_super, rolinherit is_inherit,\n" +
                "  rolcreaterole can_createrole, rolcreatedb can_createdb,\n" +
                "  rolcanlogin can_login, rolreplication is_replication,\n" +
                "  rolconnlimit conn_limit, rolvaliduntil valid_until,\n" +
                "  rolbypassrls bypass_rls, rolconfig config,\n" +
                "  D.description\n" +
                "from pg_catalog.pg_roles R\n" +
                "  left join pg_catalog.pg_shdescription D on D.objoid = R.oid",
                memConn, new Object[]{}, new Object[]{});

        // Q12: pg_auth_members
        comparePs("Q12_pg_auth_members",
                "select member id, roleid role_id, admin_option\n" +
                "          from pg_catalog.pg_auth_members order by id, roleid::text",
                memConn, new Object[]{}, new Object[]{});

        // Q13: pg_tablespace
        comparePs("Q13_pg_tablespace",
                "select T.oid::bigint as id, T.spcname as name,\n" +
                "       T.xmin as state_number, pg_catalog.pg_get_userbyid(T.spcowner) as owner,\n" +
                "       pg_catalog.pg_tablespace_location(T.oid) as location,\n" +
                "       T.spcoptions as options,\n" +
                "       D.description as comment\n" +
                "from pg_catalog.pg_tablespace T\n" +
                "  left join pg_catalog.pg_shdescription D on D.objoid = T.oid",
                memConn, new Object[]{}, new Object[]{});

        // Q14: tablespace+database ACL union
        comparePs("Q14_tablespace_db_acl",
                "select T.oid as object_id,\n" +
                "                 T.spcacl as acl\n" +
                "          from pg_catalog.pg_tablespace T\n" +
                "          union all\n" +
                "          select T.oid as object_id,\n" +
                "                 T.datacl as acl\n" +
                "          from pg_catalog.pg_database T",
                memConn, new Object[]{}, new Object[]{});

        // Q15: pg_namespace listing
        comparePs("Q15_pg_namespace",
                "select N.oid::bigint as id,\n" +
                "       N.xmin as state_number,\n" +
                "       nspname as name,\n" +
                "       D.description,\n" +
                "       pg_catalog.pg_get_userbyid(N.nspowner) as \"owner\"\n" +
                "from pg_catalog.pg_namespace N\n" +
                "  left join pg_catalog.pg_description D on N.oid = D.objoid\n" +
                "order by case when nspname = pg_catalog.current_schema() then -1::bigint else N.oid::bigint end",
                memConn, new Object[]{}, new Object[]{});

        // Q16: usesuper from pg_user
        comparePs("Q16_usesuper",
                "select usesuper\nfrom pg_user\nwhere usename = current_user",
                memConn, new Object[]{}, new Object[]{});

        // Q17: pg_event_trigger listing
        comparePs("Q17_pg_event_trigger",
                "select t.oid as id,\n" +
                "       t.xmin as state_number,\n" +
                "       t.evtname as name,\n" +
                "       t.evtevent as event,\n" +
                "       t.evtfoid as routine_id,\n" +
                "       pg_catalog.pg_get_userbyid(t.evtowner) as owner,\n" +
                "       t.evttags as tags,\n" +
                "       case when t.evtenabled = 'D' then 1 else 0 end as is_disabled\n" +
                "from pg_catalog.pg_event_trigger t",
                memConn, new Object[]{}, new Object[]{});

        // Q18: pg_foreign_data_wrapper listing
        comparePs("Q18_pg_fdw",
                "select fdw.oid as id,\n" +
                "       fdw.xmin as state_number,\n" +
                "       fdw.fdwname as name,\n" +
                "       pr.proname as handler,\n" +
                "       nspc.nspname as handler_schema,\n" +
                "       pr2.proname as validator,\n" +
                "       nspc2.nspname as validator_schema,\n" +
                "       fdw.fdwoptions as options,\n" +
                "       pg_catalog.pg_get_userbyid(fdw.fdwowner) as \"owner\"\n" +
                "from pg_catalog.pg_foreign_data_wrapper fdw\n" +
                "     left outer join pg_catalog.pg_proc pr on fdw.fdwhandler = pr.oid\n" +
                "     left outer join pg_catalog.pg_namespace nspc on pr.pronamespace = nspc.oid\n" +
                "     left outer join pg_catalog.pg_proc pr2 on fdw.fdwvalidator = pr2.oid\n" +
                "     left outer join pg_catalog.pg_namespace nspc2 on pr2.pronamespace = nspc2.oid",
                memConn, new Object[]{}, new Object[]{});

        // Q19: pg_foreign_server listing
        comparePs("Q19_pg_foreign_server",
                "select srv.oid as id,\n" +
                "       srv.srvfdw as fdw_id,\n" +
                "       srv.xmin as state_number,\n" +
                "       srv.srvname as name,\n" +
                "       srv.srvtype as type,\n" +
                "       srv.srvversion as version,\n" +
                "       srv.srvoptions as options,\n" +
                "       pg_catalog.pg_get_userbyid(srv.srvowner) as \"owner\"\n" +
                "from pg_catalog.pg_foreign_server srv",
                memConn, new Object[]{}, new Object[]{});

        // Q20: pg_user_mapping listing
        comparePs("Q20_pg_user_mapping",
                "select oid as id,\n" +
                "       umserver as server_id,\n" +
                "       case when umuser = 0 then null else pg_catalog.pg_get_userbyid(umuser) end as user,\n" +
                "       umoptions as options\n" +
                "from pg_catalog.pg_user_mapping\n" +
                "order by server_id",
                memConn, new Object[]{}, new Object[]{});

        // Q21: pg_am listing
        comparePs("Q21_pg_am",
                "select A.oid as access_method_id,\n" +
                "       A.xmin as state_number,\n" +
                "       A.amname as access_method_name\n" +
                "       ,\n" +
                "       A.amhandler::oid as handler_id,\n" +
                "       pg_catalog.quote_ident(N.nspname) || '.' || pg_catalog.quote_ident(P.proname) as handler_name,\n" +
                "       A.amtype as access_method_type\n" +
                "\n" +
                "from pg_am A\n" +
                "     join pg_proc P on A.amhandler::oid = P.oid\n" +
                "     join pg_namespace N on P.pronamespace = N.oid",
                memConn, new Object[]{}, new Object[]{});

        // Q22: pg_extension listing
        comparePs("Q22_pg_extension",
                "select E.oid        as id,\n" +
                "       E.xmin       as state_number,\n" +
                "       extname      as name,\n" +
                "       extversion   as version,\n" +
                "       extnamespace as schema_id,\n" +
                "       nspname      as schema_name\n" +
                "       ,\n" +
                "       array(select unnest\n" +
                "             from unnest(available_versions)\n" +
                "             where unnest > extversion) as available_updates\n" +
                "\n" +
                "from pg_catalog.pg_extension E\n" +
                "       join pg_namespace N on E.extnamespace = N.oid\n" +
                "       left join (select name, array_agg(version) as available_versions\n" +
                "                  from pg_available_extension_versions()\n" +
                "                  group by name) V on E.extname = V.name",
                memConn, new Object[]{}, new Object[]{});

        // Q23: pg_language listing
        comparePs("Q23_pg_language",
                "select l.oid as id, l.xmin state_number, lanname as name, lanpltrusted as trusted,\n" +
                "       h.proname as handler, hs.nspname as handlerSchema,\n" +
                "       i.proname as inline, isc.nspname as inlineSchema,\n" +
                "       v.proname as validator, vs.nspname as validatorSchema\n" +
                "from pg_catalog.pg_language l\n" +
                "    left join pg_catalog.pg_proc h on h.oid = lanplcallfoid\n" +
                "    left join pg_catalog.pg_namespace hs on hs.oid = h.pronamespace\n" +
                "    left join pg_catalog.pg_proc i on i.oid = laninline\n" +
                "    left join pg_catalog.pg_namespace isc on isc.oid = i.pronamespace\n" +
                "    left join pg_catalog.pg_proc v on v.oid = lanvalidator\n" +
                "    left join pg_catalog.pg_namespace vs on vs.oid = v.pronamespace\n" +
                "order by lanname",
                memConn, new Object[]{}, new Object[]{});

        // Q24: pg_description global
        comparePs("Q24_desc_global",
                "select D.objoid id, case\n" +
                "    when 'pg_catalog.pg_event_trigger'::regclass = classoid then 'T'\n" +
                "    when 'pg_catalog.pg_am'::regclass = classoid then 'A'\n" +
                "    when 'pg_catalog.pg_cast'::regclass = classoid then 'C'\n" +
                "    when 'pg_catalog.pg_foreign_data_wrapper'::regclass = classoid then 'W'\n" +
                "    when 'pg_catalog.pg_foreign_server'::regclass = classoid then 'S'\n" +
                "    when 'pg_catalog.pg_language'::regclass = classoid then 'L'\n" +
                "    when 'pg_catalog.pg_extension'::regclass = classoid then 'E'\n" +
                "\n" +
                "  end as kind,\n" +
                "  D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "where classoid in (\n" +
                "  'pg_catalog.pg_event_trigger'::regclass,\n" +
                "  'pg_catalog.pg_am'::regclass,\n" +
                "  'pg_catalog.pg_cast'::regclass,\n" +
                "  'pg_catalog.pg_foreign_data_wrapper'::regclass,\n" +
                "  'pg_catalog.pg_foreign_server'::regclass,\n" +
                "  'pg_catalog.pg_language'::regclass\n" +
                "  ,\n" +
                "  'pg_catalog.pg_extension'::regclass\n" +
                "\n" +
                ")",
                memConn, new Object[]{}, new Object[]{});

        // Q25: ACL union (fdw/language/namespace/foreign_server)
        comparePs("Q25_acl_global",
                "select T.oid as object_id,\n" +
                "                 T.fdwacl as acl\n" +
                "          from pg_catalog.pg_foreign_data_wrapper T\n" +
                "          union all\n" +
                "          select T.oid as object_id,\n" +
                "                 T.lanacl as acl\n" +
                "          from pg_catalog.pg_language T\n" +
                "          union all\n" +
                "          select T.oid as object_id,\n" +
                "                 T.nspacl as acl\n" +
                "          from pg_catalog.pg_namespace T\n" +
                "          union all\n" +
                "          select T.oid as object_id,\n" +
                "                 T.srvacl as acl\n" +
                "          from pg_catalog.pg_foreign_server T",
                memConn, new Object[]{}, new Object[]{});

        // Q26: pg_cast listing
        comparePs("Q26_pg_cast",
                "select C.oid,\n" +
                "       C.xmin as state_number,\n" +
                "       C.castsource as castsource_id,\n" +
                "       pg_catalog.quote_ident(SN.nspname) || '.' || pg_catalog.quote_ident(S.typname) as castsource_name,\n" +
                "       C.casttarget as casttarget_id,\n" +
                "       pg_catalog.quote_ident(TN.nspname) || '.' || pg_catalog.quote_ident(T.typname) as casttarget_name,\n" +
                "       C.castfunc as castfunc_id,\n" +
                "       pg_catalog.quote_ident(FN.nspname) || '.' || pg_catalog.quote_ident(F.proname) as castfunc_name,\n" +
                "       C.castcontext,\n" +
                "       C.castmethod\n" +
                "from pg_cast C\n" +
                "     left outer join pg_proc F on C.castfunc::oid = F.oid\n" +
                "     left outer join pg_namespace FN on F.pronamespace = FN.oid\n" +
                "     join pg_type S on C.castsource::oid = S.oid\n" +
                "     join pg_namespace SN on S.typnamespace = SN.oid\n" +
                "     join pg_type T on C.casttarget::oid = T.oid\n" +
                "     join pg_namespace TN on T.typnamespace = TN.oid",
                memConn, new Object[]{}, new Object[]{});

        // Q27: pg_depend extension members
        comparePs("Q27_extension_depend",
                "select E.oid   as extension_id,\n" +
                "       D.objid as member_id\n" +
                "from pg_extension E\n" +
                "     join pg_depend D on E.oid = D.refobjid and\n" +
                "                         D.refclassid = 'pg_extension'::regclass::oid\n" +
                "where D.deptype = 'e'\n" +
                "order by extension_id",
                memConn, new Object[]{}, new Object[]{});

        // =====================================================================
        // PARAMETERIZED QUERIES (bind nsOid for public schema)
        // All use ?::oid for namespace OID parameters
        // =====================================================================

        // Q28: object listing big UNION, 7 params all nsOid
        comparePs("Q28_big_union_oids",
                "select T.oid as oid,\n" +
                "       relnamespace as schemaId,\n" +
                "       pg_catalog.translate(relkind, 'rmvpfS', 'rmvrfS') as kind\n" +
                "from pg_catalog.pg_class T\n" +
                "where relnamespace in ( ? )\n" +
                "  and relkind in ('r', 'm', 'v', 'p', 'f', 'S')\n" +
                "union all\n" +
                "select T.oid,\n" +
                "       T.typnamespace,\n" +
                "       'T' as kind\n" +
                "from pg_catalog.pg_type T\n" +
                "     left outer join pg_catalog.pg_class C on T.typrelid = C.oid\n" +
                "where T.typnamespace in ( ? )\n" +
                "  and ( T.typtype in ('d','e') or\n" +
                "        C.relkind = 'c'::\"char\" or\n" +
                "        (T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or\n" +
                "        T.typtype = 'p' and not T.typisdefined )\n" +
                "union all\n" +
                "select oid,\n" +
                "       collnamespace,\n" +
                "       'C' as kind\n" +
                "from pg_catalog.pg_collation\n" +
                "where collnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       oprnamespace,\n" +
                "       'O' as kind\n" +
                "from pg_catalog.pg_operator\n" +
                "where oprnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       opcnamespace,\n" +
                "       'c' as kind\n" +
                "from pg_catalog.pg_opclass\n" +
                "where opcnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       opfnamespace,\n" +
                "       'F' as kind\n" +
                "from pg_catalog.pg_opfamily\n" +
                "where opfnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       pronamespace,\n" +
                "       case when prokind != 'a' then 'R'\n" +
                "            else 'a'\n" +
                "            end as kind\n" +
                "from pg_catalog.pg_proc\n" +
                "where pronamespace in ( ? )",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // Q29: object listing with names UNION, 7 params all nsOid
        comparePs("Q29_big_union_names",
                "select T.oid as oid,\n" +
                "       relnamespace as schemaId,\n" +
                "       pg_catalog.translate(relkind, 'rmvpfS', 'rmvrfS') as kind,\n" +
                "       relname as name\n" +
                "from pg_catalog.pg_class T\n" +
                "where relnamespace in ( ? )\n" +
                "  and relkind in ('r', 'm', 'v', 'p', 'f', 'S')\n" +
                "union all\n" +
                "select T.oid,\n" +
                "       T.typnamespace,\n" +
                "       'T',\n" +
                "       T.typname\n" +
                "from pg_catalog.pg_type T\n" +
                "     left outer join pg_catalog.pg_class C on T.typrelid = C.oid\n" +
                "where T.typnamespace in ( ? )\n" +
                "  and ( T.typtype in ('d','e') or\n" +
                "        C.relkind = 'c'::\"char\" or\n" +
                "        (T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or\n" +
                "        T.typtype = 'p' and not T.typisdefined )\n" +
                "union all\n" +
                "select oid,\n" +
                "       collnamespace,\n" +
                "       'C',\n" +
                "       collname\n" +
                "from pg_catalog.pg_collation\n" +
                "where collnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       oprnamespace,\n" +
                "       'O',\n" +
                "       oprname\n" +
                "from pg_catalog.pg_operator\n" +
                "where oprnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       opcnamespace,\n" +
                "       'c',\n" +
                "       opcname\n" +
                "from pg_catalog.pg_opclass\n" +
                "where opcnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       opfnamespace,\n" +
                "       'F',\n" +
                "       opfname\n" +
                "from pg_catalog.pg_opfamily\n" +
                "where opfnamespace in ( ? )\n" +
                "union all\n" +
                "select oid,\n" +
                "       pronamespace,\n" +
                "       case when prokind != 'a' then 'R'\n" +
                "            else 'a'\n" +
                "            end,\n" +
                "       proname\n" +
                "from pg_catalog.pg_proc\n" +
                "where pronamespace in ( ? )\n" +
                "order by schemaId",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // Q30: pg_proc arg info, 1 param nsOid
        comparePs("Q30_proc_args",
                "select pronamespace as schemaId,\n" +
                "       oid as majorOid,\n" +
                "       proargnames as argNames,\n" +
                "       proargmodes as argModes,\n" +
                "       array_length(proargtypes, 1) as nArgs\n" +
                "from pg_catalog.pg_proc\n" +
                "where pronamespace in ( ? )\n" +
                "order by schemaId",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q31: pg_attribute CTE, 1 param nsOid
        comparePs("Q31_column_names",
                "with T as ( select T.oid as oid,\n" +
                "                                     T.relkind as kind,\n" +
                "                                     T.relnamespace as schemaId\n" +
                "            from pg_catalog.pg_class T\n" +
                "            where T.relnamespace in ( ? )\n" +
                "              and T.relkind in ('r', 'm', 'v', 'f', 'p')\n" +
                "          )\n" +
                "select T.schemaId as schemaId,\n" +
                "       T.oid as majorOid,\n" +
                "       pg_catalog.translate(T.kind, 'rmvpf', 'rmvrf') as kind,\n" +
                "       C.attnum as position,\n" +
                "       C.attname as name\n" +
                "from T\n" +
                "     join pg_catalog.pg_attribute C on T.oid = C.attrelid\n" +
                "where C.attnum > 0\n" +
                "  and not C.attisdropped\n" +
                "order by schemaId, majorOid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q32: pg_sequence listing, 1 param nsOid
        comparePs("Q32_sequence_listing",
                "select cls.xmin as sequence_state_number,\n" +
                "       sq.seqrelid as sequence_id,\n" +
                "       cls.relname as sequence_name,\n" +
                "       pg_catalog.format_type(sq.seqtypid, null) as data_type,\n" +
                "       sq.seqstart as start_value,\n" +
                "       sq.seqincrement as inc_value,\n" +
                "       sq.seqmin as min_value,\n" +
                "       sq.seqmax as max_value,\n" +
                "       sq.seqcache as cache_size,\n" +
                "       sq.seqcycle as cycle_option,\n" +
                "       pg_catalog.pg_get_userbyid(cls.relowner) as \"owner\"\n" +
                "from pg_catalog.pg_sequence sq\n" +
                "    join pg_class cls on sq.seqrelid = cls.oid\n" +
                "    where cls.relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q33: pg_type listing, 1 param nsOid
        comparePs("Q33_type_listing",
                "select T.oid as type_id,\n" +
                "       T.xmin as type_state_number,\n" +
                "       T.typname as type_name,\n" +
                "       T.typtype as type_sub_kind,\n" +
                "       T.typcategory as type_category,\n" +
                "       T.typrelid as class_id,\n" +
                "       T.typbasetype as base_type_id,\n" +
                "       case when T.typtype in ('c','e') then null\n" +
                "            else pg_catalog.format_type(T.typbasetype, T.typtypmod) end as type_def,\n" +
                "       T.typndims as dimensions_number,\n" +
                "       T.typdefault as default_expression,\n" +
                "       T.typnotnull as mandatory,\n" +
                "       pg_catalog.pg_get_userbyid(T.typowner) as \"owner\"\n" +
                "from pg_catalog.pg_type T\n" +
                "         left outer join pg_catalog.pg_class C\n" +
                "             on T.typrelid = C.oid\n" +
                "where T.typnamespace = ?::oid\n" +
                "  and (T.typtype in ('d','e') or\n" +
                "       C.relkind = 'c'::\"char\" or\n" +
                "       (T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or\n" +
                "       T.typtype = 'p' and not T.typisdefined)\n" +
                "order by 1",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q34: table listing, 1 param nsOid
        comparePs("Q34_table_listing",
                "select T.relkind as table_kind,\n" +
                "       T.relname as table_name,\n" +
                "       T.oid as table_id,\n" +
                "       T.xmin as table_state_number,\n" +
                "       false as table_with_oids,\n" +
                "       T.reltablespace as tablespace_id,\n" +
                "       T.reloptions as options,\n" +
                "       T.relpersistence as persistence,\n" +
                "       (select pg_catalog.array_agg(inhparent::bigint order by inhseqno)::varchar from pg_catalog.pg_inherits where T.oid = inhrelid) as ancestors,\n" +
                "       (select pg_catalog.array_agg(inhrelid::bigint order by inhrelid)::varchar from pg_catalog.pg_inherits where T.oid = inhparent) as successors,\n" +
                "       T.relispartition as is_partition,\n" +
                "       pg_catalog.pg_get_partkeydef(T.oid) as partition_key,\n" +
                "       pg_catalog.pg_get_expr(T.relpartbound, T.oid) as partition_expression,\n" +
                "       T.relam am_id,\n" +
                "       pg_catalog.pg_get_userbyid(T.relowner) as \"owner\"\n" +
                "from pg_catalog.pg_class T\n" +
                "where relnamespace = ?::oid\n" +
                "       and relkind in ('r', 'm', 'v', 'f', 'p')\n" +
                "order by table_kind, table_id",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q35: pg_foreign_table, 1 param nsOid
        comparePs("Q35_foreign_table",
                "select ft.ftrelid as table_id,\n" +
                "       srv.srvname as table_server,\n" +
                "       ft.ftoptions as table_options,\n" +
                "       pg_catalog.pg_get_userbyid(cls.relowner) as \"owner\"\n" +
                "from pg_catalog.pg_foreign_table ft\n" +
                "     left outer join pg_catalog.pg_foreign_server srv on ft.ftserver = srv.oid\n" +
                "     join pg_catalog.pg_class cls on ft.ftrelid = cls.oid\n" +
                "where cls.relnamespace = ?::oid\n" +
                "order by table_id",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q36: schema_arg_types CTE, 3 params all nsOid
        comparePs("Q36_schema_arg_types",
                "with schema_procs as (select prorettype, proargtypes, proallargtypes\n" +
                "                      from pg_catalog.pg_proc\n" +
                "                      where pronamespace = ?::oid),\n" +
                "     schema_opers as (select oprleft, oprright, oprresult\n" +
                "                      from pg_catalog.pg_operator\n" +
                "                      where oprnamespace = ?::oid),\n" +
                "     schema_aggregates as (select A.aggtranstype , A.aggmtranstype\n" +
                "                           from pg_catalog.pg_aggregate A\n" +
                "                           join pg_catalog.pg_proc P\n" +
                "                             on A.aggfnoid = P.oid\n" +
                "                           where P.pronamespace = ?::oid),\n" +
                "     schema_arg_types as ( select prorettype as type_id\n" +
                "                           from schema_procs\n" +
                "                           union\n" +
                "                           select distinct unnest(proargtypes) as type_id\n" +
                "                           from schema_procs\n" +
                "                           union\n" +
                "                           select distinct unnest(proallargtypes) as type_id\n" +
                "                           from schema_procs\n" +
                "                           union\n" +
                "                           select oprleft as type_id\n" +
                "                           from schema_opers\n" +
                "                           where oprleft is not null\n" +
                "                           union\n" +
                "                           select oprright as type_id\n" +
                "                           from schema_opers\n" +
                "                           where oprright is not null\n" +
                "                           union\n" +
                "                           select oprresult as type_id\n" +
                "                           from schema_opers\n" +
                "                           where oprresult is not null\n" +
                "                           union\n" +
                "                           select aggtranstype::oid as type_id\n" +
                "                           from schema_aggregates\n" +
                "                           union\n" +
                "                           select aggmtranstype::oid as type_id\n" +
                "                           from schema_aggregates\n" +
                "\n" +
                "                           )\n" +
                "select type_id, pg_catalog.format_type(type_id, null) as type_spec\n" +
                "from schema_arg_types\n" +
                "where type_id <> 0",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid});

        // Q37: routines, 1 param nsOid
        comparePs("Q37_routines",
                "with languages as (select oid as lang_oid, lanname as lang\n" +
                "                   from pg_catalog.pg_language),\n" +
                "     routines as (select proname as r_name,\n" +
                "                         prolang as lang_oid,\n" +
                "                         oid as r_id,\n" +
                "                         xmin as r_state_number,\n" +
                "                         proargnames as arg_names,\n" +
                "                         proargmodes as arg_modes,\n" +
                "                         proargtypes::int[] as in_arg_types,\n" +
                "                         proallargtypes::int[] as all_arg_types,\n" +
                "                         pg_catalog.pg_get_expr(proargdefaults, 0) as arg_defaults,\n" +
                "                         provariadic as arg_variadic_id,\n" +
                "                         prorettype as ret_type_id,\n" +
                "                         proretset as ret_set,\n" +
                "                         prokind as kind,\n" +
                "                         provolatile as volatile_kind,\n" +
                "                         proisstrict as is_strict,\n" +
                "                         prosecdef as is_security_definer,\n" +
                "                         proconfig as configuration_parameters,\n" +
                "                         procost as cost,\n" +
                "                         pg_catalog.pg_get_userbyid(proowner) as \"owner\",\n" +
                "                         prorows as rows ,\n" +
                "                         proleakproof as is_leakproof  ,\n" +
                "                         proparallel as concurrency_kind\n" +
                "                  from pg_catalog.pg_proc\n" +
                "                  where pronamespace = ?::oid\n" +
                "                    and not (prokind = 'a'))\n" +
                "select *\n" +
                "from routines natural join languages",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q38: aggregates, 1 param nsOid
        comparePs("Q38_aggregates",
                "select P.oid as aggregate_id,\n" +
                "       P.xmin as state_number,\n" +
                "       P.proname as aggregate_name,\n" +
                "       P.proargnames as arg_names,\n" +
                "       P.proargmodes as arg_modes,\n" +
                "       P.proargtypes::int[] as in_arg_types,\n" +
                "       P.proallargtypes::int[] as all_arg_types,\n" +
                "       A.aggtransfn::oid as transition_function_id,\n" +
                "       A.aggtransfn::regproc::text as transition_function_name,\n" +
                "       A.aggtranstype as transition_type,\n" +
                "       A.aggfinalfn::oid as final_function_id,\n" +
                "       case when A.aggfinalfn::oid = 0 then null else A.aggfinalfn::regproc::varchar end as final_function_name,\n" +
                "       case when A.aggfinalfn::oid = 0 then 0 else P.prorettype end as final_return_type,\n" +
                "       A.agginitval as initial_value,\n" +
                "       A.aggsortop as sort_operator_id,\n" +
                "       case when A.aggsortop = 0 then null else A.aggsortop::regoper::varchar end as sort_operator_name,\n" +
                "       pg_catalog.pg_get_userbyid(P.proowner) as \"owner\"\n" +
                "       ,\n" +
                "       A.aggfinalextra as final_extra,\n" +
                "       A.aggtransspace as state_size,\n" +
                "       A.aggmtransfn::oid as moving_transition_id,\n" +
                "       case when A.aggmtransfn::oid = 0 then null else A.aggmtransfn::regproc::varchar end as moving_transition_name,\n" +
                "       A.aggminvtransfn::oid as inverse_transition_id,\n" +
                "       case when A.aggminvtransfn::oid = 0 then null else A.aggminvtransfn::regproc::varchar end as inverse_transition_name,\n" +
                "       A.aggmtranstype::oid as moving_state_type,\n" +
                "       A.aggmtransspace as moving_state_size,\n" +
                "       A.aggmfinalfn::oid as moving_final_id,\n" +
                "       case when A.aggmfinalfn::oid = 0 then null else A.aggmfinalfn::regproc::varchar end as moving_final_name,\n" +
                "       A.aggmfinalextra as moving_final_extra,\n" +
                "       A.aggminitval as moving_initial_value,\n" +
                "       A.aggkind as aggregate_kind,\n" +
                "       A.aggnumdirectargs as direct_args\n" +
                "\n" +
                "       ,\n" +
                "       A.aggcombinefn::oid as combine_function_id,\n" +
                "       case when A.aggcombinefn::oid = 0 then null else A.aggcombinefn::regproc::varchar end as combine_function_name,\n" +
                "       A.aggserialfn::oid as serialization_function_id,\n" +
                "       case when A.aggserialfn::oid = 0 then null else A.aggserialfn::regproc::varchar end as serialization_function_name,\n" +
                "       A.aggdeserialfn::oid as deserialization_function_id,\n" +
                "       case when A.aggdeserialfn::oid = 0 then null else A.aggdeserialfn::regproc::varchar end as deserialization_function_name,\n" +
                "       P.proparallel as concurrency_kind\n" +
                "\n" +
                "from pg_catalog.pg_aggregate A\n" +
                "     join pg_catalog.pg_proc P\n" +
                "       on A.aggfnoid = P.oid\n" +
                "where P.pronamespace = ?::oid\n" +
                "order by P.oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q39: operators, 1 param nsOid
        comparePs("Q39_operators",
                "select O.oid as op_id,\n" +
                "       O.xmin as state_number,\n" +
                "       oprname as op_name,\n" +
                "       oprkind as op_kind,\n" +
                "       oprleft as arg_left_type_id,\n" +
                "       oprright as arg_right_type_id,\n" +
                "       oprresult as arg_result_type_id,\n" +
                "       oprcode::oid as main_id,\n" +
                "       oprcode::varchar as main_name,\n" +
                "       oprrest::oid as restrict_id,\n" +
                "       oprrest::varchar as restrict_name,\n" +
                "       oprjoin::oid as join_id,\n" +
                "       oprjoin::varchar as join_name,\n" +
                "       oprcom::oid as com_id,\n" +
                "       oprcom::regoper::varchar as com_name,\n" +
                "       oprnegate::oid as neg_id,\n" +
                "       oprnegate::regoper::varchar as neg_name,\n" +
                "       oprcanmerge as merges,\n" +
                "       oprcanhash as hashes,\n" +
                "       pg_catalog.pg_get_userbyid(O.oprowner) as \"owner\"\n" +
                "from pg_catalog.pg_operator O\n" +
                "where oprnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q40: collation listing, 1 param nsOid
        comparePs("Q40_collation",
                "select oid as id,\n" +
                "       xmin as state_number,\n" +
                "       collname as name,\n" +
                "       collcollate as lc_collate,\n" +
                "       collctype as lc_ctype,\n" +
                "       pg_catalog.pg_get_userbyid(collowner) as \"owner\"\n" +
                "from pg_catalog.pg_collation\n" +
                "where collnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q41: opclass listing, 1 param nsOid
        comparePs("Q41_opclass",
                "select O.oid as id,\n" +
                "       O.xmin as state_number,\n" +
                "       opcname as name,\n" +
                "       opcintype::regtype::varchar as in_type,\n" +
                "       case when opckeytype = 0 then null else opckeytype::regtype::varchar end as key_type,\n" +
                "       opcdefault as is_default,\n" +
                "       opcfamily as family_id,\n" +
                "       opfname as family,\n" +
                "       opcmethod as access_method_id,\n" +
                "       pg_catalog.pg_get_userbyid(O.opcowner) as \"owner\"\n" +
                "from pg_catalog.pg_opclass O\n" +
                "     join pg_catalog.pg_opfamily F on F.oid = opcfamily\n" +
                "where opcnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q42: opfamily listing, 1 param nsOid
        comparePs("Q42_opfamily",
                "select O.oid as id,\n" +
                "       O.xmin as state_number,\n" +
                "       opfname as name,\n" +
                "       opfmethod as access_method_id,\n" +
                "       pg_catalog.pg_get_userbyid(O.opfowner) as \"owner\"\n" +
                "from pg_catalog.pg_opfamily O\n" +
                "where opfnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q43: pg_amop oids, 1 param nsOid
        comparePs("Q43_amop_oids",
                "select pg_amop.oid\n" +
                "from pg_catalog.pg_amop\n" +
                "         join pg_catalog.pg_opfamily on pg_opfamily.oid = amopfamily\n" +
                "where opfnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q44: pg_amop details, 2 params both nsOid
        comparePs("Q44_amop_details",
                "select O.oid as id,\n" +
                "       O.amopstrategy as strategy,\n" +
                "       O.amopopr as op_id,\n" +
                "       O.amopopr::regoperator::varchar as op_sig,\n" +
                "       O.amopsortfamily as sort_family_id,\n" +
                "       SF.opfname as sort_family,\n" +
                "       O.amopfamily as family_id,\n" +
                "       C.oid as class_id\n" +
                "from pg_catalog.pg_amop O\n" +
                "     left join pg_opfamily F on O.amopfamily = F.oid\n" +
                "     left join pg_opfamily SF on O.amopsortfamily = SF.oid\n" +
                "     left join pg_depend D on D.classid = 'pg_amop'::regclass and O.oid = D.objid and D.objsubid = 0\n" +
                "     left join pg_opclass C on D.refclassid = 'pg_opclass'::regclass and C.oid = D.refobjid and D.refobjsubid = 0\n" +
                "where C.opcnamespace = ?::oid or C.opcnamespace is null and F.opfnamespace = ?::oid\n" +
                "order by C.oid, F.oid",
                memConn,
                new Object[]{memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid});

        // Q45: pg_amproc oids, 1 param nsOid
        comparePs("Q45_amproc_oids",
                "select pg_amproc.oid\n" +
                "from pg_catalog.pg_amproc\n" +
                "         join pg_catalog.pg_opfamily on pg_opfamily.oid = amprocfamily\n" +
                "where opfnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q46: pg_amproc details, 2 params both nsOid
        comparePs("Q46_amproc_details",
                "select P.oid as id,\n" +
                "       P.amprocnum as num,\n" +
                "       P.amproc::oid as proc_id,\n" +
                "       P.amproc::regprocedure::varchar as proc_sig,\n" +
                "       P.amproclefttype::regtype::varchar as left_type,\n" +
                "       P.amprocrighttype::regtype::varchar as right_type,\n" +
                "       P.amprocfamily as family_id,\n" +
                "       C.oid as class_id\n" +
                "from pg_catalog.pg_amproc P\n" +
                "     left join pg_opfamily F on P.amprocfamily = F.oid\n" +
                "     left join pg_depend D on D.classid = 'pg_amproc'::regclass and P.oid = D.objid and D.objsubid = 0\n" +
                "     left join pg_opclass C on D.refclassid = 'pg_opclass'::regclass and C.oid = D.refobjid and D.refobjsubid = 0\n" +
                "where C.opcnamespace = ?::oid or C.opcnamespace is null and F.opfnamespace = ?::oid\n" +
                "order by C.oid, F.oid",
                memConn,
                new Object[]{memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid});

        // Q47: index listing (oids only), 1 param nsOid
        comparePs("Q47_index_oids",
                "select IX.indexrelid\n" +
                "from pg_catalog.pg_index IX,\n" +
                "     pg_catalog.pg_class IC\n" +
                "where IC.oid = IX.indrelid\n" +
                "  and IC.relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q48: index head, 1 param nsOid
        comparePs("Q48_index_head",
                "select tab.oid               table_id,\n" +
                "       tab.relkind           table_kind,\n" +
                "       ind_stor.relname      index_name,\n" +
                "       ind_head.indexrelid   index_id,\n" +
                "       ind_stor.xmin         state_number,\n" +
                "       ind_head.indisunique  is_unique,\n" +
                "       ind_head.indisprimary is_primary,\n" +
                "       ind_head.indnullsnotdistinct nulls_not_distinct,\n" +
                "       pg_catalog.pg_get_expr(ind_head.indpred, ind_head.indrelid) as condition,\n" +
                "       (select pg_catalog.array_agg(inhparent::bigint order by inhseqno)::varchar from pg_catalog.pg_inherits where ind_stor.oid = inhrelid) as ancestors,\n" +
                "       ind_stor.reltablespace tablespace_id,\n" +
                "       opcmethod as access_method_id\n" +
                "from pg_catalog.pg_class tab\n" +
                "         join pg_catalog.pg_index ind_head\n" +
                "              on ind_head.indrelid = tab.oid\n" +
                "         join pg_catalog.pg_class ind_stor\n" +
                "              on tab.relnamespace = ind_stor.relnamespace and ind_stor.oid = ind_head.indexrelid\n" +
                "         left join pg_catalog.pg_opclass on pg_opclass.oid = ANY(indclass)\n" +
                "where tab.relnamespace = ?::oid\n" +
                "        and tab.relkind in ('r', 'm', 'v', 'p')\n" +
                "        and ind_stor.relkind in ('i', 'I')",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q49: index_columns. THIS IS THE "k" ERROR SOURCE, 1 param nsOid
        System.out.println("*** SPECIAL FOCUS: Q49 index_columns (the 'k' column error) ***");
        comparePs("Q49_index_columns_KEY",
                "select ind_head.indexrelid index_id,\n" +
                "       k col_idx,\n" +
                "       k <= indnkeyatts in_key,\n" +
                "       ind_head.indkey[k-1] column_position,\n" +
                "       ind_head.indoption[k-1] column_options,\n" +
                "       ind_head.indcollation[k-1] as collation,\n" +
                "       colln.nspname as collation_schema,\n" +
                "       collname as collation_str,\n" +
                "       ind_head.indclass[k-1] as opclass,\n" +
                "       case when opcdefault then null else opcn.nspname end as opclass_schema,\n" +
                "       case when opcdefault then null else opcname end as opclass_str,\n" +
                "       case\n" +
                "           when indexprs is null then null\n" +
                "           when ind_head.indkey[k-1] = 0 then chr(27) || pg_catalog.pg_get_indexdef(ind_head.indexrelid, k::int, true)\n" +
                "           else pg_catalog.pg_get_indexdef(ind_head.indexrelid, k::int, true)\n" +
                "       end as expression,\n" +
                "       amcanorder can_order\n" +
                "from pg_catalog.pg_index ind_head\n" +
                "         join pg_catalog.pg_class ind_stor\n" +
                "              on ind_stor.oid = ind_head.indexrelid\n" +
                "cross join unnest(ind_head.indkey) with ordinality u(u, k)\n" +
                "left join pg_catalog.pg_collation\n" +
                "on pg_collation.oid = ind_head.indcollation[k-1]\n" +
                "left join pg_catalog.pg_namespace colln on collnamespace = colln.oid\n" +
                "cross join pg_catalog.pg_indexam_has_property(ind_stor.relam, 'can_order') amcanorder\n" +
                "         left join pg_catalog.pg_opclass\n" +
                "                   on pg_opclass.oid = ind_head.indclass[k-1]\n" +
                "         left join pg_catalog.pg_namespace opcn on opcnamespace = opcn.oid\n" +
                "where ind_stor.relnamespace = ?::oid\n" +
                "  and ind_stor.relkind in ('i', 'I')\n" +
                "order by index_id, k",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q50: constraint oids, 1 param nsOid
        comparePs("Q50_constraint_oids",
                "select oid\nfrom pg_catalog.pg_constraint\nwhere conrelid != 0 and connamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q51: constraint details, 2 params both nsOid
        comparePs("Q51_constraint_details",
                "select T.oid table_id,\n" +
                "       relkind table_kind,\n" +
                "       C.oid::bigint con_id,\n" +
                "       C.xmin::varchar::bigint con_state_id,\n" +
                "       conname con_name,\n" +
                "       contype con_kind,\n" +
                "       conkey con_columns,\n" +
                "       conindid index_id,\n" +
                "       confrelid ref_table_id,\n" +
                "       condeferrable is_deferrable,\n" +
                "       condeferred is_init_deferred,\n" +
                "       confupdtype on_update,\n" +
                "       confdeltype on_delete,\n" +
                "       connoinherit no_inherit,\n" +
                "       pg_catalog.pg_get_expr(conbin, T.oid) con_expression,\n" +
                "       confkey ref_columns,\n" +
                "       conexclop::int[] excl_operators,\n" +
                "       array(select unnest::regoper::varchar from unnest(conexclop)) excl_operators_str\n" +
                "from pg_catalog.pg_constraint C\n" +
                "         join pg_catalog.pg_class T\n" +
                "              on C.conrelid = T.oid\n" +
                "where relkind in ('r', 'v', 'f', 'p')\n" +
                "  and relnamespace = ?::oid\n" +
                "  and contype in ('p', 'u', 'f', 'c', 'x')\n" +
                "  and connamespace = ?::oid",
                memConn,
                new Object[]{memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid});

        // Q52: rewrite oids, 1 param nsOid
        comparePs("Q52_rewrite_oids",
                "select RU.oid\n" +
                "from pg_catalog.pg_rewrite RU,\n" +
                "     pg_catalog.pg_class RC\n" +
                "where RC.oid = RU.ev_class\n" +
                "  and RC.relnamespace = ?::oid\n" +
                "  and not RU.rulename = '_RETURN'",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q53: policy oids, 1 param nsOid
        comparePs("Q53_policy_oids",
                "select P.oid\nfrom pg_catalog.pg_policy P\n     join pg_catalog.pg_class C on polrelid = C.oid\nwhere relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q54: policy details, 1 param nsOid
        comparePs("Q54_policy_details",
                "select\n" +
                "       P.oid id,\n" +
                "       P.xmin as state_number,\n" +
                "       polname policyname,\n" +
                "       polrelid table_id,\n" +
                "       polpermissive as permissive,\n" +
                "       polroles roles,\n" +
                "       polcmd cmd,\n" +
                "       pg_get_expr(polqual, polrelid) qual,\n" +
                "       pg_get_expr(polwithcheck, polrelid) with_check\n" +
                "from pg_catalog.pg_policy P\n" +
                "       join pg_catalog.pg_class C on polrelid = C.oid\n" +
                "where relnamespace = ?::oid\n" +
                "order by polrelid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q55: trigger oids, 1 param nsOid
        comparePs("Q55_trigger_oids",
                "select TG.oid\n" +
                "from pg_catalog.pg_trigger TG,\n" +
                "     pg_catalog.pg_class TC\n" +
                "where TC.oid = TG.tgrelid\n" +
                "  and TC.relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q56: pg_description objects, 11 params all nsOid
        comparePs("Q56_desc_objects",
                "select D.objoid id, pg_catalog.array_agg(D.objsubid) sub_ids\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_class C on D.objoid = C.oid\n" +
                "where C.relnamespace = ?::oid and C.relkind != 'c' and D.classoid = 'pg_catalog.pg_class'::regclass\n" +
                "group by D.objoid\n" +
                "union all\n" +
                "select T.oid id, pg_catalog.array_agg(D.objsubid)\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_type T on T.oid = D.objoid or T.typrelid = D.objoid\n" +
                "  left join pg_catalog.pg_class C on T.typrelid = C.oid\n" +
                "where T.typnamespace = ?::oid and (C.relkind = 'c' or C.relkind is null)\n" +
                "group by T.oid\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_constraint C on D.objoid = C.oid\n" +
                "where C.connamespace = ?::oid and D.classoid = 'pg_catalog.pg_constraint'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_trigger T on T.oid = D.objoid\n" +
                "  join pg_catalog.pg_class C on C.oid = T.tgrelid\n" +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_trigger'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_rewrite R on R.oid = D.objoid\n" +
                "  join pg_catalog.pg_class C on C.oid = R.ev_class\n" +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_rewrite'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_proc P on P.oid = D.objoid\n" +
                "where P.pronamespace = ?::oid and D.classoid = 'pg_catalog.pg_proc'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_operator O on O.oid = D.objoid\n" +
                "where O.oprnamespace = ?::oid and D.classoid = 'pg_catalog.pg_operator'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_opclass O on O.oid = D.objoid\n" +
                "where O.opcnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opclass'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_opfamily O on O.oid = D.objoid\n" +
                "where O.opfnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opfamily'::regclass\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_collation C on C.oid = D.objoid\n" +
                "where C.collnamespace = ?::oid and D.classoid = 'pg_catalog.pg_collation'::regclass\n" +
                "\n" +
                "union all\n" +
                "select D.objoid id, array[D.objsubid]\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_policy P on P.oid = D.objoid\n" +
                "  join pg_catalog.pg_class C on P.polrelid = C.oid\n" +
                "where C.relnamespace = ?::oid  and D.classoid = 'pg_catalog.pg_policy'::regclass",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // Q57: pg_description details, 11 params all nsOid
        comparePs("Q57_desc_details",
                "select D.objoid id, C.relkind::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_class C on D.objoid = C.oid\n" +
                "where C.relnamespace = ?::oid and C.relkind != 'c' and D.classoid = 'pg_catalog.pg_class'::regclass\n" +
                "union all\n" +
                "select T.oid id, 'T'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_type T on T.oid = D.objoid or T.typrelid = D.objoid\n" +
                "  left join pg_catalog.pg_class C on T.typrelid = C.oid\n" +
                "where T.typnamespace = ?::oid and (C.relkind = 'c' or C.relkind is null)\n" +
                "union all\n" +
                "select D.objoid id, pg_catalog.translate(C.contype, 'pufc', 'kkxz')::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_constraint C on D.objoid = C.oid\n" +
                "where C.connamespace = ?::oid and D.classoid = 'pg_catalog.pg_constraint'::regclass\n" +
                "union all\n" +
                "select D.objoid id, 't'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_trigger T on T.oid = D.objoid\n" +
                "  join pg_catalog.pg_class C on C.oid = T.tgrelid\n" +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_trigger'::regclass\n" +
                "union all\n" +
                "select D.objoid id, 'R'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_rewrite R on R.oid = D.objoid\n" +
                "  join pg_catalog.pg_class C on C.oid = R.ev_class\n" +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_rewrite'::regclass\n" +
                "union all\n" +
                "select D.objoid id, 'F'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_proc P on P.oid = D.objoid\n" +
                "where P.pronamespace = ?::oid and D.classoid = 'pg_catalog.pg_proc'::regclass\n" +
                "union all\n" +
                "select D.objoid id, 'O'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_operator O on O.oid = D.objoid\n" +
                "where O.oprnamespace = ?::oid and D.classoid = 'pg_catalog.pg_operator'::regclass\n" +
                "union all\n" +
                "select D.objoid id, 'f'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_opfamily O on O.oid = D.objoid\n" +
                "where O.opfnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opfamily'::regclass\n" +
                "union all\n" +
                "select D.objoid id, 'c'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_opclass O on O.oid = D.objoid\n" +
                "where O.opcnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opclass'::regclass\n" +
                "  union all\n" +
                "select D.objoid id, 'C'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "  join pg_catalog.pg_collation C on C.oid = D.objoid\n" +
                "where C.collnamespace = ?::oid and D.classoid = 'pg_catalog.pg_collation'::regclass\n" +
                "\n" +
                "  union all\n" +
                "select D.objoid id, 'P'::char as kind, D.objsubid sub_id, D.description\n" +
                "from pg_catalog.pg_description D\n" +
                "       join pg_catalog.pg_policy P on P.oid = D.objoid\n" +
                "       join pg_catalog.pg_class C on P.polrelid = C.oid\n" +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_policy'::regclass",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // Q58: ACL with xid, 6 params: nsOid, xid, nsOid, xid, nsOid, xid
        // Use "0" for xid to get all rows (age(0::xid) is very large)
        comparePs("Q58_acl_with_xid",
                "select T.oid as object_id,\n" +
                "                 T.relacl as acl\n" +
                "          from pg_catalog.pg_class T\n" +
                "          where relnamespace = ?::oid\n" +
                "            and pg_catalog.age(T.xmin) <= pg_catalog.age(?::varchar::xid)\n" +
                "          union all\n" +
                "          select T.oid as object_id,\n" +
                "                 T.proacl as acl\n" +
                "          from pg_catalog.pg_proc T\n" +
                "          where pronamespace = ?::oid\n" +
                "            and pg_catalog.age(T.xmin) <= pg_catalog.age(?::varchar::xid)\n" +
                "          union all\n" +
                "          select T.oid as object_id,\n" +
                "                 T.typacl as acl\n" +
                "          from pg_catalog.pg_type T\n" +
                "          where typnamespace = ?::oid\n" +
                "            and pg_catalog.age(T.xmin) <= pg_catalog.age(?::varchar::xid)\n" +
                "          order by object_id",
                memConn,
                new Object[]{memNsOid, "0", memNsOid, "0", memNsOid, "0"},
                new Object[]{memNsOid, "0", memNsOid, "0", memNsOid, "0"});

        // Q59: attribute ACL, 2 params: nsOid, xid
        comparePs("Q59_attr_acl",
                "select T.oid as object_id,\n" +
                "               A.attnum as attr_position,\n" +
                "               A.attacl as acl\n" +
                "        from pg_catalog.pg_attribute A join pg_catalog.pg_class T on T.oid = A.attrelid\n" +
                "        where relnamespace = ?::oid\n" +
                "          and attnum > 0\n" +
                "          and pg_catalog.age(A.xmin) <= pg_catalog.age(?::varchar::xid)\n" +
                "        order by object_id, attr_position",
                memConn,
                new Object[]{memNsOid, "0"},
                new Object[]{memNsOid, "0"});

        // Q60: pg_depend seq-to-table, 1 param nsOid
        comparePs("Q60_depend_seq",
                "select D.objid as dependent_id,\n" +
                "       D.refobjid as owner_id,\n" +
                "       D.refobjsubid as owner_subobject_id\n" +
                "from pg_depend D\n" +
                "  join pg_class C_SEQ on D.objid    = C_SEQ.oid and D.classid    = 'pg_class'::regclass::oid\n" +
                "  join pg_class C_TAB on D.refobjid = C_TAB.oid and D.refclassid = 'pg_class'::regclass::oid\n" +
                "where C_SEQ.relkind = 'S'\n" +
                "  and C_TAB.relkind = 'r'\n" +
                "  and D.refobjsubid <> 0\n" +
                "  and (D.deptype = 'a' or D.deptype = 'i')\n" +
                "  and C_TAB.relnamespace = ?::oid\n" +
                "order by owner_id",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q61: pg_get_viewdef, 3 params: nsOid, xid, xid
        comparePs("Q61_viewdef",
                "select T.relkind as view_kind,\n" +
                "       T.oid as view_id,\n" +
                "       pg_catalog.pg_get_viewdef(T.oid, true) as source_text\n" +
                "from pg_catalog.pg_class T\n" +
                "     join pg_catalog.pg_namespace N on T.relnamespace = N.oid\n" +
                "where N.oid = ?::oid\n" +
                "  and T.relkind in ('m','v')\n" +
                "  and (pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) or exists(\n" +
                "  select A.attrelid from pg_catalog.pg_attribute A where A.attrelid = T.oid and pg_catalog.age(A.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)))",
                memConn,
                new Object[]{memNsOid, "0", "0"},
                new Object[]{memNsOid, "0", "0"});

        // Q62: function source, 1 param nsOid
        comparePs("Q62_function_source",
                "with system_languages as ( select oid as lang\n" +
                "                           from pg_catalog.pg_language\n" +
                "                           where lanname in ('c','internal') )\n" +
                "select oid as id,\n" +
                "       pg_catalog.pg_get_function_arguments(oid) as arguments_def,\n" +
                "       pg_catalog.pg_get_function_result(oid) as result_def,\n" +
                "       pg_catalog.pg_get_function_sqlbody(oid) as sqlbody_def,\n" +
                "       prosrc as source_text\n" +
                "from pg_catalog.pg_proc\n" +
                "where pronamespace = ?::oid\n" +
                "  and not (prokind = 'a')\n" +
                "  and prolang not in (select lang from system_languages)\n" +
                "  and prosrc is not null",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // Q63: SHOW TRANSACTION ISOLATION LEVEL
        comparePs("Q63_show_txn_iso",
                "SHOW TRANSACTION ISOLATION LEVEL",
                memConn, new Object[]{}, new Object[]{});

        // =====================================================================
        // SUMMARY
        // =====================================================================
        System.out.println("\n========================================");
        System.out.println("SUMMARY (db-log-4.txt, empty database)");
        System.out.println("========================================");
        System.out.println("OK:           " + totalOk);
        System.out.println("Differences:  " + totalDiff);
        System.out.println("MEM errors:   " + totalMemErr);
        System.out.println("Both errors:  " + totalBothErr);
        System.out.println("Total:        " + (totalOk + totalDiff + totalMemErr + totalBothErr));

        assertAgainstKnownGaps();

        System.out.println("\n--- OK queries (" + okQueries.size() + ") ---");
        for (String q : okQueries) System.out.println("  " + q);

        System.out.println("\n--- Diff queries (" + diffQueries.size() + ") ---");
        for (String q : diffQueries) System.out.println("  " + q);

        System.out.println("\n--- Memgres errors (" + memErrQueries.size() + ") ---");
        for (String q : memErrQueries) System.out.println("  " + q);



        // Cleanup
        memConn.close();
        memgres.close();
    }


    // =========================================================================
    // 快照解析与比对
    // =========================================================================

    private static Map<String, Expected> parse(String table) {
        Map<String, Expected> snapshot = new LinkedHashMap<>();
        String name = null;
        List<String> lines = new ArrayList<>();
        for (String line : table.lines().toList()) {
            if (line.startsWith("## ")) {
                if (name != null) snapshot.put(name, toExpected(lines));
                name = line.substring(3);
                lines = new ArrayList<>();
            } else if (name != null && !line.isEmpty()) {
                lines.add(line);
            }
        }
        if (name != null) snapshot.put(name, toExpected(lines));
        return snapshot;
    }

    private static Expected toExpected(List<String> lines) {
        if (lines.isEmpty()) return new Expected(List.of(), List.of(), "empty");
        String first = lines.get(0);
        if (first.startsWith("((empty")) return new Expected(List.of(), List.of(), "empty");
        if (first.startsWith("((nocols")) return new Expected(List.of(), emptyRows(first), "nocols");
        if (first.startsWith("((error")) return new Expected(List.of(), List.of(), "error");
        List<String> columns = splitRow(first);
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) rows.add(splitRow(line));
        return new Expected(columns, rows, null);
    }

    /** {@code ((nocols:N))} 表示 N 行、但没有任何可比较的列。 */
    private static List<List<String>> emptyRows(String first) {
        int colon = first.indexOf(':');
        int close = first.indexOf(')', colon);
        int n = Integer.parseInt(first.substring(colon + 1, close));
        List<List<String>> rows = new ArrayList<>(n);
        for (int i = 0; i < n; i++) rows.add(List.of());
        return rows;
    }

    /** 按未转义的 {@code |} 切一行；裸 {@code \N} 是 SQL NULL。 */
    private static List<String> splitRow(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                raw.append(c).append(line.charAt(++i));
            } else if (c == '|') {
                cells.add(decode(raw.toString()));
                raw.setLength(0);
            } else {
                raw.append(c);
            }
        }
        cells.add(decode(raw.toString()));
        return cells;
    }

    /** 还原 {@code \|}、{@code \n}、{@code \\}；裸 {@code \N} 是 NULL。 */
    private static String decode(String raw) {
        if (raw.equals("\\N")) return null;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                out.append(next == 'n' ? '\n' : next);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** 差异描述；null 表示一致。 */
    private static String difference(Expected expected, List<Map<String, String>> memRows) {
        if (memRows == null) return "引擎执行报错";
        if (expected.isEmpty()) {
            return memRows.isEmpty() ? null : "PG 零行，引擎 " + memRows.size() + " 行";
        }
        if (expected.hasNoColumns()) {
            return memRows.size() == expected.rows().size() ? null
                    : "行数不同: PG=" + expected.rows().size() + " 引擎=" + memRows.size();
        }
        if (memRows.size() != expected.rows().size()) {
            return "行数不同: PG=" + expected.rows().size() + " 引擎=" + memRows.size();
        }
        List<String> memColumns = new ArrayList<>(memRows.isEmpty() ? List.<String>of()
                : projected(memRows.get(0)).keySet());
        if (!expected.columns().equals(memColumns)) {
            return "列不同: PG=" + expected.columns() + " 引擎=" + memColumns;
        }
        for (int r = 0; r < expected.rows().size(); r++) {
            List<String> expRow = expected.rows().get(r);
            Map<String, String> memRow = projected(memRows.get(r));
            for (int c = 0; c < expRow.size(); c++) {
                String column = expected.columns().get(c);
                String actualValue = memRow.get(column);
                if (!Objects.equals(expRow.get(c), actualValue)) {
                    return "第 " + (r + 1) + " 行 " + column + ": PG=" + trunc(expRow.get(c))
                            + " 引擎=" + trunc(actualValue);
                }
            }
        }
        return null;
    }

    /** 去掉不比较的列（OID、xmin、版本串等），保持列顺序。 */
    private static Map<String, String> projected(Map<String, String> row) {
        Map<String, String> kept = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : row.entrySet()) {
            if (!isSkippedColumn(e.getKey())) kept.put(e.getKey(), e.getValue());
        }
        return kept;
    }

    /**
     * 扩展协议下的对照：参数只有引擎这一份，期望值在 PG 上采集时用的是同一批语义等价参数
     * （{@code public}/{@code pg_catalog} 的 nsOid、xid 快照门限），因此这里只跑引擎侧。
     */
    static void comparePs(String name, String sql, Connection memConn, Object[] memParams, Object[] ignoredPgParams) {
        System.out.println("--- " + name + " ---");
        Expected expected = SNAPSHOT.get(name);
        if (expected == null) throw new AssertionError("PG18.7 快照里没有这条查询: " + name);

        List<Map<String, String>> memRows = runPs(memConn, sql, memParams, "MEM");
        String difference = difference(expected, memRows);
        if (difference == null) {
            totalOk++;
            System.out.println("  OK");
        } else if (memRows == null) {
            totalMemErr++;
            diffQueries.add(name);
            System.out.println("  *** 引擎报错: " + difference);
        } else {
            totalDiff++;
            diffQueries.add(name);
            System.out.println("  *** " + difference);
        }
        System.out.println();
    }

    /** 与 KNOWN_GAPS 比对：只能缩短，不能变长。 */
    void assertAgainstKnownGaps() {
        Set<String> differing = new TreeSet<>(diffQueries);
        System.out.println("与 PG 18.7 有差异的查询 (" + differing.size() + "): " + differing);
        Set<String> unexpected = new TreeSet<>(differing);
        unexpected.removeAll(KNOWN_GAPS);
        Set<String> healed = new TreeSet<>(KNOWN_GAPS);
        healed.removeAll(differing);

        assertTrue(unexpected.isEmpty(),
                unexpected.size() + " 条查询与 PG 18.7 的差异不在已知清单里（新增差异）: " + unexpected);
        assertTrue(healed.isEmpty(),
                healed.size() + " 条已知差距已经不再复现，请从 KNOWN_GAPS 里删除: " + healed);
    }

    static boolean isSkippedColumn(String col) {
        String lc = col.toLowerCase();
        // Skip OID-valued columns (they differ between Memgres and PG)
        if (lc.contains("oid")) return true;
        if (lc.endsWith("_id")) return true;
        if (lc.equals("id")) return true;
        if (lc.contains("state_number")) return true;
        if (lc.equals("xmin")) return true;
        if (lc.equals("schemaid")) return true;
        if (lc.equals("majoroid")) return true;
        if (lc.equals("handler_id")) return true;
        if (lc.equals("family_id")) return true;
        if (lc.equals("access_method_id")) return true;
        if (lc.equals("con_state_id")) return true;
        if (lc.equals("index_id")) return true;
        if (lc.equals("table_id")) return true;
        if (lc.equals("sequence_id")) return true;
        if (lc.equals("class_id")) return true;
        if (lc.equals("base_type_id")) return true;
        if (lc.equals("type_id")) return true;
        if (lc.equals("trigger_id")) return true;
        if (lc.equals("rule_id")) return true;
        if (lc.equals("view_id")) return true;
        if (lc.equals("schema_id")) return true;
        if (lc.equals("column_state_number")) return true;
        if (lc.equals("trigger_state_number")) return true;
        if (lc.equals("rule_state_number")) return true;
        if (lc.equals("type_state_number")) return true;
        if (lc.equals("sequence_state_number")) return true;
        if (lc.equals("r_state_number")) return true;
        if (lc.equals("table_state_number")) return true;
        // Version string will always differ
        if (lc.equals("version")) return true;
        // Startup time will always differ
        if (lc.equals("startup_time")) return true;
        // Transaction IDs differ
        if (lc.equals("transaction_id")) return true;
        if (lc.equals("current_txid")) return true;
        return false;
    }

    static List<Map<String, String>> runPs(Connection conn, String sql, Object[] params, String label) {
        try {
            PreparedStatement ps = conn.prepareStatement(sql);
            for (int i = 0; i < params.length; i++) {
                Object p = params[i];
                if (p instanceof Integer) {
                    ps.setInt(i + 1, (Integer) p);
                } else if (p instanceof String) {
                    ps.setString(i + 1, (String) p);
                } else if (p instanceof Long) {
                    ps.setLong(i + 1, (Long) p);
                } else {
                    ps.setObject(i + 1, p);
                }
            }
            ResultSet rs = ps.executeQuery();
            ResultSetMetaData md = rs.getMetaData();
            int colCount = md.getColumnCount();
            List<Map<String, String>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, String> row = new LinkedHashMap<>();
                for (int c = 1; c <= colCount; c++) {
                    row.put(md.getColumnLabel(c), rs.getString(c));
                }
                rows.add(row);
            }
            rs.close();
            ps.close();
            return rows;
        } catch (SQLException e) {
            String msg = e.getMessage() != null ? e.getMessage().replaceAll("\\n", " ") : "null";
            System.out.println("  " + label + " ERROR: " + msg.substring(0, Math.min(250, msg.length())));
            return null;
        }
    }

    static void printRowDiff(List<Map<String, String>> memRows, List<Map<String, String>> pgRows) {
        // Find a "name" column
        String nameCol = findNameColumn(memRows);
        if (nameCol == null) nameCol = findNameColumn(pgRows);

        if (nameCol != null) {
            Set<String> memNames = new TreeSet<>();
            for (Map<String, String> r : memRows) { String v = r.get(nameCol); if (v != null) memNames.add(v); }
            Set<String> pgNames = new TreeSet<>();
            for (Map<String, String> r : pgRows) { String v = r.get(nameCol); if (v != null) pgNames.add(v); }
            Set<String> onlyMem = new TreeSet<>(memNames); onlyMem.removeAll(pgNames);
            Set<String> onlyPg = new TreeSet<>(pgNames); onlyPg.removeAll(memNames);
            if (!onlyMem.isEmpty()) {
                System.out.println("  Only in MEM (" + nameCol + "): " + (onlyMem.size() > 30 ? onlyMem.size() + " items" : onlyMem));
            }
            if (!onlyPg.isEmpty()) {
                System.out.println("  Only in PG (" + nameCol + "): " + (onlyPg.size() > 30 ? onlyPg.size() + " items" : onlyPg));
            }
        } else {
            if (memRows.size() <= 5) System.out.println("  MEM rows: " + memRows);
            if (pgRows.size() <= 5) System.out.println("  PG rows: " + pgRows);
        }
    }

    static String findNameColumn(List<Map<String, String>> rows) {
        if (rows == null || rows.isEmpty()) return null;
        for (String col : rows.get(0).keySet()) {
            if (col.contains("name") && !col.contains("schema") && !col.contains("handler") && !col.contains("validator")) {
                return col;
            }
        }
        for (String col : rows.get(0).keySet()) {
            if (col.equals("kind")) return col;
        }
        return null;
    }

    static int getOid(Connection conn, String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static String getStr(Connection conn, String sql) {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (rs.next()) return rs.getString(1);
            return "null";
        } catch (SQLException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static String trunc(String s) {
        if (s == null) return "null";
        return s.length() > 80 ? s.substring(0, 77) + "..." : s;
    }
}
