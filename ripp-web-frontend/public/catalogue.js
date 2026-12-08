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

function groupAvailabilityUrl({ trackerId, ripId }) {
    return `${api}/${encodeURIComponent(trackerId)}/${encodeURIComponent(ripId)}/group-availability`;
}

function seederCount(count) {
    return `${number.format(count)} ${count === 1 ? "seeder" : "seeders"}`;
}

async function showCatalogue() {
    const query = params.get("q")?.trim() ?? "";
    document.getElementById("search").value = query;
    document.getElementById("clear-search").hidden = !query;
    const status = document.getElementById("list-status");
    const list = document.getElementById("rips");
    try {
        const search = new URLSearchParams({ grouped: "true" });
        if (query) search.set("q", query);
        const rips = await readJson(`${api}?${search}`);
        if (rips.length === 0) {
            status.textContent = query ? "No files match your search." : "No files have been published yet.";
            return;
        }
        const availability = new IntersectionObserver(entries => {
            for (const { isIntersecting, target } of entries) {
                if (isIntersecting) {
                    availability.unobserve(target);
                    showListCount(target);
                }
            }
        });
        for (const rip of rips) {
            const row = document.createElement("li");
            const link = document.createElement("a");
            const details = new URLSearchParams({ trackerId: rip.trackerId, ripId: rip.ripId });
            if (query) details.set("q", query);
            link.href = `rip.html?${details}`;
            const name = document.createElement("strong");
            name.textContent = rip.fileName;
            const seeders = document.createElement("span");
            seeders.textContent = "Checking…";
            seeders.dataset.url = groupAvailabilityUrl(rip);
            const size = document.createElement("span");
            size.textContent = formatBytes(rip.fileSize);
            link.append(name, seeders, size);
            row.append(link);
            list.append(row);
            availability.observe(seeders);
        }
        status.textContent = `${number.format(rips.length)} ${rips.length === 1 ? "file" : "files"}`;
    } catch {
        status.textContent = "Could not load the catalogue. Reload to try again.";
    }
}

async function showListCount(element) {
    try {
        const result = await readJson(element.dataset.url);
        if (result.status === "known") {
            element.textContent = seederCount(result.seederCount);
        } else if (result.status === "partial" && result.seederCount > 0) {
            element.textContent = `At least ${seederCount(result.seederCount)}`;
        } else {
            element.textContent = "Availability unknown";
        }
    } catch {
        element.textContent = "Availability unknown";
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

    document.getElementById("file-size").textContent = formatBytes(rip.fileSize);
    document.getElementById("chunk-size").textContent = formatBytes(rip.chunkSize);
    document.getElementById("chunk-count").textContent = number.format(rip.chunkCount);
    if (rip.windowsPackageUrl === "/downloads/RIPP-Windows-x64.zip") {
        document.getElementById("windows-package").href = rip.windowsPackageUrl;
        document.getElementById("windows-setup").hidden = false;
    }
    const id = document.getElementById("rip-id");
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
    let source = rip.trackerBaseUrl ? rip : null;
    showSource(rip, false);
    document.getElementById("rip-content").hidden = false;
    const refresh = document.getElementById("refresh");
    async function updateAvailability() {
        const result = await showAvailability(groupAvailabilityUrl(source ?? rip), refresh);
        if (result) source = result.download;
        showSource(source ?? rip, Boolean(source));
    }
    refresh.addEventListener("click", updateAvailability);
    await updateAvailability();
}

function showSource({ trackerId, ripId, fileName }, canOpen) {
    document.title = `${fileName} · RIPP Catalogue`;
    document.getElementById("file-name").textContent = fileName;
    document.getElementById("tracker-id").textContent = trackerId;
    const id = document.getElementById("rip-id");
    if (id.value !== ripId) {
        id.value = ripId;
        document.getElementById("copy-status").textContent = "";
    }
    const open = document.getElementById("open-in-ripp");
    open.href = `ripp://download?${new URLSearchParams({ trackerId, ripId })}`;
    open.hidden = !canOpen;
    document.getElementById("handoff-help").hidden = !canOpen;
}

async function showAvailability(url, refresh) {
    const status = document.getElementById("availability-status");
    const checked = document.getElementById("checked");
    refresh.disabled = true;
    status.textContent = "Checking for seeders…";
    checked.hidden = true;
    try {
        const result = await readJson(url);
        if (result.status === "known") {
            const count = result.seederCount;
            status.textContent = count === 0 ? "No seeders are currently available."
                : `${seederCount(count)} available`;
        } else if (result.status === "partial" && result.seederCount > 0) {
            status.textContent = `At least ${seederCount(result.seederCount)} available. Some sources could not be checked.`;
        } else {
            status.textContent = "Availability is unknown. Try refreshing.";
        }
        const time = document.getElementById("checked-at");
        time.dateTime = result.checkedAt;
        time.textContent = new Date(result.checkedAt).toLocaleString();
        checked.hidden = false;
        return result;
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
