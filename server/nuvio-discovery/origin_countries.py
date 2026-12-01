"""Production and origin country evidence used by household recommendations."""
from collections import Counter
from functools import lru_cache
import json
from pathlib import Path


@lru_cache(maxsize=1)
def country_codes():
    # The Cinemeta country field uses both display names and abbreviations.
    names = {'US': 'United States', 'GB': 'United Kingdom', 'KR': 'South Korea',
             'KP': 'North Korea', 'DK': 'Denmark', 'SE': 'Sweden', 'NO': 'Norway',
             'FI': 'Finland', 'DE': 'Germany', 'FR': 'France', 'JP': 'Japan', 'CN': 'China',
             'IN': 'India', 'CA': 'Canada', 'ES': 'Spain', 'AU': 'Australia', 'IT': 'Italy',
             'BR': 'Brazil', 'MX': 'Mexico', 'HK': 'Hong Kong', 'TW': 'Taiwan', 'IR': 'Iran'}
    aliases = {'usa': 'US', 'u.s.a.': 'US', 'uk': 'GB', 'republic of korea': 'KR'}
    try:
        records = json.loads(Path('/usr/share/iso-codes/json/iso_3166-1.json').read_text())['3166-1']
    except (OSError, ValueError, KeyError):
        records = []
    for record in records:
        code = record['alpha_2']
        names.setdefault(code, record.get('common_name', record['name']))
        for field in ('name', 'official_name', 'common_name', 'alpha_3'):
            if record.get(field):
                aliases[record[field].casefold()] = code
    # Minimal containers may lack the display-name registry. Verified ISO codes still match.
    for code in (
        'AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR BS BT '
        'BV BW BY BZ CA CC CD CF CG CH CI CK CL CM CN CO CR CU CV CW CX CY CZ DE DJ DK DM DO DZ EC EE EG EH '
        'ER ES ET FI FJ FK FM FO FR GA GB GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY HK HM HN HR HT '
        'HU ID IE IL IM IN IO IQ IR IS IT JE JM JO JP KE KG KH KI KM KN KP KR KW KY KZ LA LB LC LI LK LR LS '
        'LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ MR MS MT MU MV MW MX MY MZ NA NC NE NF NG NI '
        'NL NO NP NR NU NZ OM PA PE PF PG PH PK PL PM PN PR PS PT PW PY QA RE RO RS RU RW SA SB SC SD SE SG '
        'SH SI SJ SK SL SM SN SO SR SS ST SV SX SY SZ TC TD TF TG TH TJ TK TL TM TN TO TR TT TV TW TZ UA UG '
        'UM US UY UZ VA VC VE VG VI VN VU WF WS YE YT ZA ZM ZW '
    ).split():
        names.setdefault(code, code)
    for code, name in names.items():
        aliases[code.lower()] = aliases[name.casefold()] = code
    return aliases, names


def countries(values):
    if not isinstance(values, (list, tuple, set)):
        return []
    aliases, names = country_codes()
    clean = set()
    for value in values:
        if isinstance(value, str) and 0 < len(value.strip()) <= 70:
            code = aliases.get(value.strip().casefold())
            if code:
                clean.add(names[code])
    return sorted(clean)


def origin_countries(meta, *, cinemeta=False):
    """Use title-level production/origin metadata. Availability, language and release regions are unrelated."""
    values = []
    for field in ('mkbtvOriginCountries', 'origin_country', 'production_countries'):
        group = meta.get(field)
        if isinstance(group, list):
            values.extend(v.get('iso_3166_1') or v.get('name') if isinstance(v, dict) else v for v in group)
    if cinemeta:
        country = meta.get('country')
        if isinstance(country, str):
            values.extend(country.split(','))
        elif isinstance(country, list):
            values.extend(country)
    return countries(values)


def origin_preferences(groups):
    votes = Counter()
    for origins in groups:
        if origins:
            votes.update({country: 1 / len(origins) for country in origins})
    total = sum(votes.values())
    return {country: weight / total for country, weight in votes.items()}


def origin_affinity(origins, weights):
    return sum(weights.get(country, 0) for country in origins) / len(origins) if origins else 0
