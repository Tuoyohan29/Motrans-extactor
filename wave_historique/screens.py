"""Lecture des dumps uiautomator de Wave Business (aucun geste ici, que du texte)."""
import re
import xml.etree.ElementTree as ET

PACKAGE = "com.wave.business"
HOME_ACTIVITY = "MerchantHomeActivity"
RECEIPT_ACTIVITY = "MerchantReceiptActivity"
LOCK_ACTIVITY = "RestrictedLockScreenActivity"

# Textes de boutons d'argent ou d'action : aucun appui ne doit jamais tomber dessus.
FORBIDDEN_TEXTS = (
    "rembourser", "partager", "transfert", "payer marchand", "envoi de lien", "retrait",
    "encaisser", "coffre", "confirmer", "envoyer", "valider", "annuler la transaction",
)

_BOUNDS = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")


def parse_bounds(text):
    m = _BOUNDS.fullmatch(text or "")
    return tuple(int(g) for g in m.groups()) if m else None


def center(bounds):
    l, t, r, b = bounds
    return (l + r) // 2, (t + b) // 2


def contains(bounds, x, y):
    l, t, r, b = bounds
    return l <= x < r and t <= y < b


def _rid(node):
    return node.get("resource-id", "").split("/")[-1]


def parse_dump(xml_text):
    """Racine ElementTree d'un dump (tolere le bruit avant '<?xml' ou '<hierarchy')."""
    start = xml_text.find("<hierarchy")
    if start < 0:
        raise ValueError("dump sans <hierarchy>")
    return ET.fromstring(xml_text[start:])


def texts(root):
    """Tous les textes non vides, dans l'ordre du dump."""
    return [n.get("text") for n in root.iter("node") if n.get("text")]


def activity_class(focus):
    """'com.wave.business/.MerchantHomeActivity' -> ('com.wave.business', 'MerchantHomeActivity')."""
    if not focus or "/" not in focus:
        return None, None
    pkg, cls = focus.split("/", 1)
    return pkg, cls.rsplit(".", 1)[-1]


def kind(root):
    """Type d'ecran d'apres le contenu : home / receipt / lock / other."""
    ids = {_rid(n) for n in root.iter("node")}
    if "user_history_item" in ids or "settings" in ids and "amount" in ids:
        return "home"
    if "merchant_receipt_ammount" in ids:
        return "receipt"
    if any("code" in (n.get("text") or "").lower() for n in root.iter("node")):
        return "lock"
    return "other"


def history_entries(root):
    """Entrees visibles de l'historique, du haut (recent) vers le bas.

    Chaque entree : {mainText, amount, subText, bounds}. Format exact des 3 textes :
      mainText = 'Vendu à <Prénom Initiale> <numéro 10 chiffres groupés par 2>'
      amount   = '<montant>F'
      subText  = '<J> <mois abrégé>., <HH:MM> • <Prénom Nom>'
    """
    out = []
    for item in root.iter("node"):
        if _rid(item) != "user_history_item":
            continue
        e = {"mainText": "", "amount": "", "subText": "", "bounds": parse_bounds(item.get("bounds"))}
        for n in item.iter("node"):
            rid = _rid(n)
            if rid == "main_text":
                e["mainText"] = n.get("text", "")
            elif rid == "amount":
                e["amount"] = n.get("text", "")
            elif rid == "sub_text":
                e["subText"] = n.get("text", "")
        if e["mainText"] and e["bounds"]:
            out.append(e)
    out.sort(key=lambda e: e["bounds"][1])
    return out


def entry_text(e):
    return "\n".join((e["mainText"], e["amount"], e["subText"]))


def receipt_detail(root):
    """Detail d'un paiement (MerchantReceiptActivity) : {'ID de transaction': 'T_...', ...}.

    Cles possibles : Montant net, Montant des frais Wave, Statut, Date et heure, Client,
    ID de transaction ; plus 'montant' (haut de l'ecran) et 'libelle' ('Vendu à ...').
    """
    detail, label = {}, None
    nodes = list(root.iter("node"))
    for i, n in enumerate(nodes):
        rid = _rid(n)
        if rid == "attribute":
            label = n.get("text", "")
        elif rid == "Value" and label:
            detail[label] = n.get("text", "")
            label = None
        elif rid == "merchant_receipt_ammount":
            detail["montant"] = n.get("text", "")
            if i + 1 < len(nodes) and nodes[i + 1].get("text"):
                detail["libelle"] = nodes[i + 1].get("text")
    return detail


def forbidden_rects(root):
    """Rectangles ou il est interdit d'appuyer : boutons d'argent / Rembourser / Partager.

    Un nœud est interdit si son texte est un texte interdit, ou s'il est cliquable
    (ou porte l'id merchant_receipt_refund) et contient un tel texte dans son sous-arbre.
    """
    rects = []

    def bad(s):
        s = (s or "").strip().lower()
        return any(s.startswith(f) for f in FORBIDDEN_TEXTS)

    for n in root.iter("node"):
        b = parse_bounds(n.get("bounds"))
        if not b:
            continue
        if bad(n.get("text")) or bad(n.get("content-desc")) or "refund" in _rid(n).lower():
            rects.append(b)
        elif n.get("clickable") == "true" and any(
            bad(c.get("text")) or bad(c.get("content-desc")) for c in n.iter("node") if c is not n
        ):
            rects.append(b)
    return rects


def safe_point(root, x, y):
    return not any(contains(r, x, y) for r in forbidden_rects(root))
