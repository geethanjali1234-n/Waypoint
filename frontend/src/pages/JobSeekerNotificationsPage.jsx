import { useEffect, useState } from 'react';
import { useNavigate, useOutletContext } from 'react-router-dom';
import { PageHeader, Card, Loader, EmptyState, ValidationMessage, Button } from '../components';
import notificationApi from '../api/notificationApi';
import { formatDateTime } from '../utils/dateFormat';
import './JobSeekerNotificationsPage.css';

export default function JobSeekerNotificationsPage() {
  const navigate = useNavigate();
  const outletContext = useOutletContext();
  const refreshUnreadCount = outletContext?.refreshUnreadCount;

  const [notifications, setNotifications] = useState([]);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState(null);

  useEffect(() => {
    let isMounted = true;

    notificationApi
      .listNotifications()
      .then((response) => {
        if (isMounted) setNotifications(response.data.data || []);
      })
      .catch((fetchError) => {
        if (isMounted) {
          setError(fetchError?.response?.data?.message || 'Unable to load your notifications. Please try again.');
        }
      })
      .finally(() => {
        if (isMounted) setIsLoading(false);
      });

    return () => {
      isMounted = false;
    };
  }, []);

  const handleNotificationClick = (notification) => {
    if (!notification.read) {
      setNotifications((previous) =>
        previous.map((item) => (item.id === notification.id ? { ...item, read: true } : item))
      );

      notificationApi
        .markAsRead(notification.id)
        .then(() => {
          if (refreshUnreadCount) refreshUnreadCount();
        })
        .catch(() => {
          setNotifications((previous) =>
            previous.map((item) => (item.id === notification.id ? { ...item, read: false } : item))
          );
        });
    }

    if (notification.actionUrl) {
      navigate(notification.actionUrl);
    }
  };

  const handleMarkAllRead = () => {
    const previousNotifications = notifications;
    setNotifications((previous) => previous.map((item) => ({ ...item, read: true })));

    notificationApi
      .markAllAsRead()
      .then(() => {
        if (refreshUnreadCount) refreshUnreadCount();
      })
      .catch(() => {
        setNotifications(previousNotifications);
      });
  };

  const hasUnread = notifications.some((notification) => !notification.read);

  return (
    <div>
      <PageHeader
        title="Notifications"
        subtitle="Updates on your applications and event registrations."
        action={
          hasUnread ? (
            <Button variant="secondary" onClick={handleMarkAllRead}>
              Mark all read
            </Button>
          ) : undefined
        }
      />

      {isLoading && <Loader label="Loading your notifications…" />}

      {!isLoading && error && <ValidationMessage message={error} variant="error" />}

      {!isLoading && !error && notifications.length === 0 && (
        <EmptyState
          title="No notifications yet"
          description="Updates on your applications and events will show up here."
        />
      )}

      {!isLoading && !error && notifications.length > 0 && (
        <div className="wp-job-seeker-notifications__list">
          {notifications.map((notification) => (
            <button
              type="button"
              key={notification.id}
              className="wp-job-seeker-notifications__item-button"
              onClick={() => handleNotificationClick(notification)}
            >
              <Card className={notification.read ? '' : 'wp-job-seeker-notifications__card--unread'}>
                <p className="wp-job-seeker-notifications__title">{notification.title}</p>
                <p className="wp-job-seeker-notifications__message">{notification.message}</p>
                {formatDateTime(notification.createdAt) && (
                  <p className="wp-job-seeker-notifications__timestamp">
                    {formatDateTime(notification.createdAt)}
                  </p>
                )}
              </Card>
            </button>
          ))}
        </div>
      )}
    </div>
  );
}
