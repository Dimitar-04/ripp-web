const params = new URLSearchParams(window.location.search);
const api = "api/catalogue/rips";
const number = new Intl.NumberFormat();

function formatBytes(bytes) {
    const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"];
    let unit = 0;
    while (bytes >= 1024 && unit < units.length - 1) {
        bytes /= 1024;
        unit++;
    }
    return `${bytes.toLocaleString(undefined, { maximumFractionDigits: 1 })} ${units[unit]}`;
}

async function readJson(url) {
    const response = await fetch(url);
    if (!response.ok) {
        throw Object.assign(new Error("Catalogue request failed"), { status: response.status });
    }
    return response.json();
}

async function showCatalogue() {
    const query = params.get("q")?.trim() ?? "";
    document.getElementById("search").value = query;
    document.getElementById("clear-search").hidden = !query;
    const status = document.getElementById("list-status");
    const list = document.getElementById("rips");
    try {
        const rips = await readJson(query ? `${api}?${new URLSearchParams({ q: query })}` : api);
        if (rips.length === 0) {
            status.textContent = query ? "No files match your search." : "No files have been published yet.";
            return;
        }
        for (const rip of rips) {
            const row = document.createElement("li");
            const link = document.createElement("a");
            const details = new URLSearchParams({ trackerId: rip.trackerId, ripId: rip.ripId });
            if (query) details.set("q", query);
            link.href = `rip.html?${details}`;
            const name = document.createElement("strong");
            name.textContent = rip.fileName;
            const tracker = document.createElement("span");
            tracker.textContent = rip.trackerId;
            const size = document.createElement("span");
            size.textContent = formatBytes(rip.fileSize);
            link.append(name, tracker, size);
            row.append(link);
            list.append(row);
        }
        status.textContent = `${number.format(rips.length)} ${rips.length === 1 ? "file" : "files"}`;
    } catch {
        status.textContent = "Could not load the catalogue. Reload to try again.";
    }
}

async function showDetails() {
    const query = params.get("q");
    if (query) document.getElementById("back").href = `./?${new URLSearchParams({ q: query })}`;
    const trackerId = params.get("trackerId");
    const ripId = params.get("ripId");
    const status = document.getElementById("detail-status");
    if (!trackerId || !ripId) {
        status.textContent = "Choose a file from the catalogue to see its details.";
        return;
    }
    const url = `${api}/${encodeURIComponent(trackerId)}/${encodeURIComponent(ripId)}`;
    let rip;
    try {
        rip = await readJson(url);
    } catch (error) {
        status.textContent = error.status === 400 || error.status === 404
            ? "This rip could not be found on that tracker."
            : "Could not load file details. Reload to try again.";
        return;
    }

    document.title = `${rip.fileName} · RIPP Catalogue`;
    document.getElementById("file-name").textContent = rip.fileName;
    document.getElementById("file-size").textContent = formatBytes(rip.fileSize);
    document.getElementById("chunk-size").textContent = formatBytes(rip.chunkSize);
    document.getElementById("chunk-count").textContent = number.format(rip.chunkCount);
    document.getElementById("tracker-id").textContent = rip.trackerId;
    const id = document.getElementById("rip-id");
    id.value = rip.ripId;
    document.getElementById("copy").addEventListener("click", async () => {
        const copyStatus = document.getElementById("copy-status");
        try {
            await navigator.clipboard.writeText(id.value);
            copyStatus.textContent = "Rip ID copied.";
        } catch {
            id.focus();
            id.select();
            copyStatus.textContent = "Press Ctrl+C or Command+C to copy the selected rip ID.";
        }
    });

    status.hidden = true;
    document.getElementById("rip-content").hidden = false;
    const refresh = document.getElementById("refresh");
    refresh.addEventListener("click", () => showAvailability(url, refresh));
    await showAvailability(url, refresh);
}

async function showAvailability(url, refresh) {
    const status = document.getElementById("availability-status");
    const ids = document.getElementById("seeder-ids");
    const checked = document.getElementById("checked");
    refresh.disabled = true;
    status.textContent = "Checking the tracker…";
    ids.replaceChildren();
    checked.hidden = true;
    try {
        const result = await readJson(`${url}/availability`);
        if (result.status === "known") {
            const count = result.seederCount;
            status.textContent = count === 0 ? "No seeders are currently available."
                : `${number.format(count)} ${count === 1 ? "seeder" : "seeders"} available`;
            for (const id of result.seederIds) {
                const item = document.createElement("li");
                item.textContent = id;
                ids.append(item);
            }
        } else {
            status.textContent = "Availability is unknown. Try refreshing.";
        }
        const time = document.getElementById("checked-at");
        time.dateTime = result.checkedAt;
        time.textContent = new Date(result.checkedAt).toLocaleString();
        checked.hidden = false;
    } catch {
        status.textContent = "Availability is unknown. Try refreshing.";
    } finally {
        refresh.disabled = false;
    }
}

if (document.getElementById("catalogue")) {
    showCatalogue();
} else {
    showDetails();
}
