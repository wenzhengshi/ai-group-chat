// 全局变量
let currentUser = null;
let currentRoomId = null;
let ws = null;
let allRooms = [];

// 页面加载完成后执行
window.onload = function() {
    console.log('Page loaded');
    const savedUser = localStorage.getItem('currentUser');
    if (savedUser) {
        try {
            currentUser = JSON.parse(savedUser);
            if (currentUser && currentUser.userId) {
                showChatScreen();
                return;
            }
        } catch (e) {
            localStorage.removeItem('currentUser');
        }
    }
    showLoginScreen();
};

function showLoginScreen() {
    document.getElementById('loginScreen').classList.add('active');
    document.getElementById('registerScreen').classList.remove('active');
    document.getElementById('chatScreen').classList.remove('active');
    document.getElementById('loginScreen').style.display = 'flex';
    document.getElementById('registerScreen').style.display = 'none';
    document.getElementById('chatScreen').style.display = 'none';
}

function showRegisterScreen() {
    document.getElementById('loginScreen').style.display = 'none';
    document.getElementById('registerScreen').style.display = 'flex';
    document.getElementById('chatScreen').style.display = 'none';
    document.getElementById('registerScreen').classList.add('active');
    document.getElementById('registerError').textContent = '';
}

function showChatScreen() {
    document.getElementById('loginScreen').style.display = 'none';
    document.getElementById('registerScreen').style.display = 'none';
    document.getElementById('chatScreen').style.display = 'flex';
    document.getElementById('chatScreen').classList.add('active');

    if (currentUser) {
        document.getElementById('currentUsername').textContent = currentUser.username;
        document.getElementById('avatarInitial').textContent = currentUser.username.charAt(0).toUpperCase();
        loadRooms();
    }
}

function showRegister() { showRegisterScreen(); }
function showLogin() { showLoginScreen(); }

function adjustAiCount(delta) {
    const input = document.getElementById('aiCount');
    let val = parseInt(input.value) + delta;
    val = Math.max(2, Math.min(20, val));
    input.value = val;
}

async function register() {
    const username = document.getElementById('registerUsername').value.trim();
    const password = document.getElementById('registerPassword').value;
    const confirmPassword = document.getElementById('registerConfirmPassword').value;
    const errorEl = document.getElementById('registerError');

    if (!username || !password) { errorEl.textContent = '请填写所有字段'; return; }
    if (password !== confirmPassword) { errorEl.textContent = '两次密码不一致'; return; }
    if (password.length < 3) { errorEl.textContent = '密码至少3个字符'; return; }

    try {
        const response = await fetch('/api/auth/register', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ username, password })
        });
        const data = await response.json();
        if (data.success) {
            currentUser = { userId: data.userId, username: data.username };
            localStorage.setItem('currentUser', JSON.stringify(currentUser));
            showChatScreen();
        } else {
            errorEl.textContent = data.message || '注册失败';
        }
    } catch (error) {
        errorEl.textContent = '注册失败，请重试';
    }
}

async function login() {
    const username = document.getElementById('loginUsername').value.trim();
    const password = document.getElementById('loginPassword').value;
    const errorEl = document.getElementById('loginError');

    if (!username || !password) { errorEl.textContent = '请填写所有字段'; return; }

    try {
        const response = await fetch('/api/auth/login', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ username, password })
        });
        const data = await response.json();
        if (data.success) {
            currentUser = { userId: data.userId, username: data.username };
            localStorage.setItem('currentUser', JSON.stringify(currentUser));
            showChatScreen();
        } else {
            errorEl.textContent = data.message || '登录失败';
        }
    } catch (error) {
        errorEl.textContent = '登录失败，请重试';
    }
}

function logout() {
    currentUser = null;
    currentRoomId = null;
    if (ws) { ws.close(); ws = null; }
    localStorage.removeItem('currentUser');
    showLoginScreen();
}

async function createRoom() {
    const name = document.getElementById('roomName').value.trim();
    const topic = document.getElementById('roomTopic').value.trim();
    const aiCount = parseInt(document.getElementById('aiCount').value);
    const errorEl = document.getElementById('createError');

    if (!name || !topic) { errorEl.textContent = '请填写群聊名称和话题'; return; }
    if (aiCount < 2 || aiCount > 20) { errorEl.textContent = 'AI数量需在2-20之间'; return; }

    try {
        const response = await fetch('/api/rooms/create', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ userId: currentUser.userId, name, topic, aiCount })
        });
        const data = await response.json();
        if (data.success) {
            document.getElementById('roomName').value = '';
            document.getElementById('roomTopic').value = '';
            document.getElementById('aiCount').value = '5';
            errorEl.textContent = '';
            await loadRooms();
            joinRoom(data.room.id);
        } else {
            errorEl.textContent = data.message;
        }
    } catch (error) {
        errorEl.textContent = '创建失败';
    }
}

async function loadRooms() {
    try {
        const response = await fetch(`/api/rooms/user/${currentUser.userId}`);
        const data = await response.json();
        if (data.success) {
            allRooms = data.rooms || [];
            document.getElementById('roomCount').textContent = allRooms.length;
            renderRoomList();
        }
    } catch (error) {
        console.error('Failed to load rooms:', error);
    }
}

function renderRoomList() {
    const roomListEl = document.getElementById('roomList');
    if (!roomListEl) return;

    if (allRooms.length === 0) {
        roomListEl.innerHTML = `
            <div class="empty-state">
                <svg width="48" height="48" viewBox="0 0 48 48" fill="none">
                    <rect x="4" y="8" width="40" height="32" rx="4" stroke="#ccc" stroke-width="2"/>
                    <path d="M4 16h40M16 28h16" stroke="#ccc" stroke-width="2" stroke-linecap="round"/>
                </svg>
                <p>暂无群聊，创建一个吧</p>
            </div>`;
        return;
    }

    roomListEl.innerHTML = allRooms.map(room => `
        <div class="room-item ${room.id === currentRoomId ? 'active' : ''}" onclick="joinRoom('${room.id}')">
            <div class="room-icon">${(room.name || '?').charAt(0)}</div>
            <div class="room-info">
                <div class="room-name">${room.name}</div>
                <div class="room-topic">${room.topic}</div>
            </div>
        </div>
    `).join('');
}

async function joinRoom(roomId) {
    if (ws) { ws.close(); ws = null; }
    currentRoomId = roomId;
    renderRoomList();

    const wsUrl = `ws://${window.location.host}/ws/chat/${roomId}/${currentUser.userId}`;
    ws = new WebSocket(wsUrl);
    ws.onmessage = (event) => {
        const message = JSON.parse(event.data);
        addMessageToChat(message);
    };

    try {
        const response = await fetch(`/api/rooms/${roomId}`);
        const data = await response.json();
        if (data.success && data.room) {
            document.getElementById('currentRoomName').textContent = data.room.name;
            document.getElementById('currentRoomTopic').textContent = data.room.topic;
            document.getElementById('messageInput').disabled = false;
            document.getElementById('sendButton').disabled = false;
        }
    } catch (error) {
        console.error('Failed to load room:', error);
    }

    const messagesEl = document.getElementById('messages');
    messagesEl.innerHTML = '';
    try {
        const response = await fetch(`/api/rooms/${roomId}/messages`);
        const data = await response.json();
        if (data.success && data.messages) {
            data.messages.forEach(msg => addMessageToChat(msg));
        }
    } catch (error) {
        console.error('Failed to load messages:', error);
    }
}

function addMessageToChat(message) {
    const messagesEl = document.getElementById('messages');
    if (!messagesEl) return;

    // 移除欢迎消息
    const welcome = messagesEl.querySelector('.welcome-message');
    if (welcome) welcome.remove();

    const msgDiv = document.createElement('div');
    msgDiv.className = 'message';

    if (message.type === 'SYSTEM') {
        msgDiv.classList.add('system-message');
        msgDiv.innerHTML = `<div class="message-bubble">${message.content}</div>`;
    } else {
        const isUser = message.senderId === currentUser?.userId;
        msgDiv.classList.add(isUser ? 'user-message' : 'ai-message');

        const initial = (message.senderName || '?').charAt(0).toUpperCase();
        const avatarClass = isUser ? 'user-avatar' : 'ai-avatar';
        const time = new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });

        msgDiv.innerHTML = `
            <div class="message-avatar ${avatarClass}">${initial}</div>
            <div class="message-content">
                <div class="message-sender">${message.senderName}</div>
                <div class="message-bubble">${message.content}</div>
                <div class="message-time">${time}</div>
            </div>
        `;
    }

    messagesEl.appendChild(msgDiv);
    messagesEl.scrollTop = messagesEl.scrollHeight;
}

function sendMessage() {
    const input = document.getElementById('messageInput');
    if (!input) return;
    const content = input.value.trim();
    if (!content || !ws || ws.readyState !== WebSocket.OPEN) return;
    ws.send(JSON.stringify({ senderName: currentUser.username, content: content }));
    input.value = '';
}

document.addEventListener('keydown', function(e) {
    if (e.key === 'Enter' && document.activeElement === document.getElementById('messageInput')) {
        e.preventDefault();
        sendMessage();
    }
});