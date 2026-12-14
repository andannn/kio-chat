// Display client error responses in the request's configured target.
htmx.config.responseHandling.unshift({ code: "4..", swap: true, error: false });

// OOB 插入消息后自动平滑滚动到底部
document.addEventListener("htmx:oobAfterSwap", (event) => {
    const target = event.detail.target;
    if (target?.classList.contains("chat-messages")) {
        target.scrollTop = target.scrollHeight;
    }
});

// 图片上传与发送逻辑
window.sendChatImageFile = function(file, uploadUrl) {
    if (!file || !file.type.startsWith("image/")) return;

    const img = new Image();
    const objectUrl = URL.createObjectURL(file);
    img.onload = () => {
        const width = img.naturalWidth;
        const height = img.naturalHeight;
        URL.revokeObjectURL(objectUrl);

        const formData = new FormData();
        formData.append("image", file);
        formData.append("width", width.toString());
        formData.append("height", height.toString());

        fetch(uploadUrl, {
            method: "POST",
            body: formData,
        }).catch((err) => {
            console.error("Failed to upload image", err);
            alert("发送图片失败，请重试。");
        });
    };
    img.onerror = () => {
        URL.revokeObjectURL(objectUrl);
        const formData = new FormData();
        formData.append("image", file);
        fetch(uploadUrl, {
            method: "POST",
            body: formData,
        }).catch((err) => {
            console.error("Failed to upload image", err);
            alert("发送图片失败，请重试。");
        });
    };
    img.src = objectUrl;
};

window.handleChatImageUpload = function(input) {
    const file = input.files?.[0];
    const uploadUrl = input.getAttribute("data-upload-url");
    if (file && uploadUrl) {
        window.sendChatImageFile(file, uploadUrl);
    }
    input.value = "";
};

window.sendChatFile = function(file, uploadUrl) {
    if (!file) return;

    const formData = new FormData();
    formData.append("file", file, file.name);

    fetch(uploadUrl, {
        method: "POST",
        body: formData,
    }).then(async (res) => {
        if (!res.ok) {
            const msg = await res.text().catch(() => "");
            alert(msg || "发送文件失败，请重试。");
        }
    }).catch((err) => {
        console.error("Failed to upload file", err);
        alert("发送文件失败，请重试。");
    });
};

window.handleChatFileUpload = function(input) {
    const file = input.files?.[0];
    const uploadUrl = input.getAttribute("data-upload-url");
    if (file && uploadUrl) {
        window.sendChatFile(file, uploadUrl);
    }
    input.value = "";
};

// 支持直接在输入框粘贴图片发送
document.addEventListener("paste", (event) => {
    const items = event.clipboardData?.items;
    if (!items) return;
    const input = document.getElementById("image-upload-input");
    const uploadUrl = input?.getAttribute("data-upload-url");
    if (!uploadUrl) return;

    for (let i = 0; i < items.length; i++) {
        if (items[i].type.indexOf("image") !== -1) {
            const file = items[i].getAsFile();
            if (file) {
                event.preventDefault();
                window.sendChatImageFile(file, uploadUrl);
                break;
            }
        }
    }
});

// Web Passkey (WebAuthn) 支持
function base64UrlToUint8Array(base64Url) {
    const padding = "=".repeat((4 - (base64Url.length % 4)) % 4);
    const base64 = (base64Url + padding).replace(/-/g, "+").replace(/_/g, "/");
    const raw = atob(base64);
    const bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) {
        bytes[i] = raw.charCodeAt(i);
    }
    return bytes;
}

function bufferToBase64Url(buffer) {
    const bytes = new Uint8Array(buffer);
    let binary = "";
    for (let i = 0; i < bytes.byteLength; i++) {
        binary += String.fromCharCode(bytes[i]);
    }
    return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function setLoginError(msg) {
    const el = document.getElementById("login-result");
    if (el) el.textContent = msg;
}

function setPasskeyStatus(msg) {
    const el = document.getElementById("passkey-status");
    if (el) el.textContent = msg;
}

window.loginWithPasskey = async function() {
    setLoginError("");
    if (!window.PublicKeyCredential || !navigator.credentials) {
        setLoginError("当前浏览器不支持通行密钥。");
        return;
    }

    try {
        const optRes = await fetch("/auth/passkey/login/options", { method: "POST" });
        if (!optRes.ok) {
            setLoginError("获取通行密钥登录参数失败。");
            return;
        }
        const options = await optRes.json();
        const publicKey = {
            challenge: base64UrlToUint8Array(options.challenge),
            rpId: options.rpId,
            timeout: options.timeout,
            userVerification: options.userVerification,
            allowCredentials: (options.allowCredentials || []).map((c) => ({
                type: c.type,
                id: base64UrlToUint8Array(c.id),
            })),
        };

        const credential = await navigator.credentials.get({ publicKey });
        if (!credential) return;

        const payload = {
            id: credential.id,
            rawId: bufferToBase64Url(credential.rawId),
            type: credential.type,
            response: {
                clientDataJSON: bufferToBase64Url(credential.response.clientDataJSON),
                authenticatorData: bufferToBase64Url(credential.response.authenticatorData),
                signature: bufferToBase64Url(credential.response.signature),
                userHandle: credential.response.userHandle
                    ? bufferToBase64Url(credential.response.userHandle)
                    : null,
            },
        };

        const body = new URLSearchParams({
            challenge: options.challenge,
            responseJson: JSON.stringify(payload),
        });
        const verifyRes = await fetch("/auth/passkey/login/verify", {
            method: "POST",
            headers: { "Content-Type": "application/x-www-form-urlencoded" },
            body,
        });
        if (!verifyRes.ok) {
            setLoginError("通行密钥登录失败，请重试。");
            return;
        }
        window.location.href = "/";
    } catch (err) {
        if (err && (err.name === "AbortError" || err.name === "NotAllowedError")) {
            return;
        }
        console.error("Passkey login failed", err);
        setLoginError("通行密钥登录失败，请重试。");
    }
};

window.openPasskeyDialog = function() {
    const dialog = document.getElementById("passkey-dialog");
    if (!dialog) return;
    setPasskeyStatus("");
    dialog.showModal();
    window.loadPasskeyList();
};

window.loadPasskeyList = async function() {
    const container = document.getElementById("passkey-list");
    if (!container) return;
    container.textContent = "加载中...";

    try {
        const res = await fetch("/auth/passkey/list");
        if (!res.ok) {
            container.textContent = "加载通行密钥列表失败。";
            return;
        }
        const items = await res.json();
        container.textContent = "";
        if (!items.length) {
            const empty = document.createElement("p");
            empty.className = "passkey-status";
            empty.textContent = "尚未绑定通行密钥，绑定后可在网页或手机端快捷登录。";
            container.appendChild(empty);
            return;
        }

        for (const item of items) {
            const row = document.createElement("div");
            row.className = "passkey-item";

            const info = document.createElement("div");
            info.className = "passkey-item-info";

            const labelEl = document.createElement("div");
            labelEl.className = "passkey-item-label";
            labelEl.textContent = item.label || "通行密钥";

            const idEl = document.createElement("div");
            idEl.className = "passkey-item-id";
            idEl.textContent = `${item.credentialId.slice(0, 16)}...`;

            info.appendChild(labelEl);
            info.appendChild(idEl);

            const delBtn = document.createElement("button");
            delBtn.type = "button";
            delBtn.className = "passkey-delete-btn";
            delBtn.textContent = "删除";
            delBtn.onclick = () => window.deletePasskey(item.credentialId);

            row.appendChild(info);
            row.appendChild(delBtn);
            container.appendChild(row);
        }
    } catch (err) {
        console.error("Failed to load passkeys", err);
        container.textContent = "加载通行密钥列表失败。";
    }
};

window.bindPasskey = async function() {
    setPasskeyStatus("");
    if (!window.PublicKeyCredential || !navigator.credentials) {
        setPasskeyStatus("当前浏览器不支持通行密钥。");
        return;
    }

    try {
        const optRes = await fetch("/auth/passkey/register/options", { method: "POST" });
        if (!optRes.ok) {
            setPasskeyStatus("获取绑定参数失败。");
            return;
        }
        const options = await optRes.json();
        const publicKey = {
            challenge: base64UrlToUint8Array(options.challenge),
            rp: options.rp,
            user: {
                id: base64UrlToUint8Array(options.user.id),
                name: options.user.name,
                displayName: options.user.displayName,
            },
            pubKeyCredParams: options.pubKeyCredParams,
            timeout: options.timeout,
            attestation: options.attestation,
            authenticatorSelection: options.authenticatorSelection,
            excludeCredentials: (options.excludeCredentials || []).map((c) => ({
                type: c.type,
                id: base64UrlToUint8Array(c.id),
            })),
        };

        const credential = await navigator.credentials.create({ publicKey });
        if (!credential) return;

        const payload = {
            id: credential.id,
            rawId: bufferToBase64Url(credential.rawId),
            type: credential.type,
            response: {
                clientDataJSON: bufferToBase64Url(credential.response.clientDataJSON),
                attestationObject: bufferToBase64Url(credential.response.attestationObject),
            },
        };

        const body = new URLSearchParams({
            challenge: options.challenge,
            responseJson: JSON.stringify(payload),
            label: "Web 浏览器",
        });
        const verifyRes = await fetch("/auth/passkey/register/verify", {
            method: "POST",
            headers: { "Content-Type": "application/x-www-form-urlencoded" },
            body,
        });
        if (!verifyRes.ok) {
            setPasskeyStatus("通行密钥绑定失败，请重试。");
            return;
        }
        setPasskeyStatus("通行密钥绑定成功。");
        await window.loadPasskeyList();
    } catch (err) {
        if (err && (err.name === "AbortError" || err.name === "NotAllowedError")) {
            return;
        }
        console.error("Failed to bind passkey", err);
        setPasskeyStatus("通行密钥绑定失败，请重试。");
    }
};

window.deletePasskey = async function(credentialId) {
    setPasskeyStatus("");
    try {
        const res = await fetch(`/auth/passkey/${encodeURIComponent(credentialId)}`, {
            method: "DELETE",
        });
        if (!res.ok) {
            setPasskeyStatus("删除通行密钥失败。");
            return;
        }
        setPasskeyStatus("通行密钥已删除。");
        await window.loadPasskeyList();
    } catch (err) {
        console.error("Failed to delete passkey", err);
        setPasskeyStatus("删除通行密钥失败。");
    }
};
